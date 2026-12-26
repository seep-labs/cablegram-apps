import CablegramCore
import UserNotifications

/// Local notifications for TV requests (Android `PrivateApprovals`): each new request gets Allow / Not now actions. There is no push
/// in this release, so they appear only while the app runs; the in-app card is the main path.
enum Approvals {
    static let playbackCategory = "approval.playback"
    static let profileCategory = "approval.profile"
    static let allowAction = "approval.allow"
    static let denyAction = "approval.deny"

    static func registerCategories() {
        func category(_ id: String, allow: String) -> UNNotificationCategory {
            UNNotificationCategory(identifier: id, actions: [
                // Allowing opens a private title or a profile for whoever is at the TV: on a locked phone it needs Face ID or the passcode.
                UNNotificationAction(identifier: allowAction, title: allow, options: [.authenticationRequired]),
                UNNotificationAction(identifier: denyAction, title: L("ui_not_now_a0e63d"), options: []),
            ], intentIdentifiers: [])
        }
        UNUserNotificationCenter.current().setNotificationCategories([
            category(playbackCategory, allow: L("ui_allow_once_168511")), category(profileCategory, allow: L("ui_allow_e213c1")),
            RelayConsentNotice.categoryDefinition,
        ])
    }

    /// Asked once, when the first TV can ask for something: without it no approval or relay question is ever shown.
    static func requestAuthorization() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    /// What to check before letting a phone in: its code, or, from a server that sends none, only who is setting it up.
    static func joinHint(_ approval: PendingApproval) -> String {
        approval.joinCode.map { L("join_request_check_code", $0) } ?? L("join_request_no_code")
    }

    static func notify(_ approval: PendingApproval) {
        let tv = (approval.tvName ?? "").isEmpty ? L("ui_your_tv_f04452") : approval.tvName!
        let content = UNMutableNotificationContent()
        switch approval.kind {
        case .profile:
            content.title = L("ui_wants_to_open_5ee092", tv, approval.title ?? L("ui_a_profile_4913b3"))
            content.body = approval.sharedTv ? L("ui_other_accounts_use_this_tv_too_allow_it_only_if_you_ar_7a66a8") : L("ui_allow_it_only_if_you_are_at_that_tv_2f7976")
            content.categoryIdentifier = profileCategory
        case .playback:
            content.title = L("ui_wants_to_play_a_private_title_b90ffa", tv)
            content.body = approval.title ?? L("ui_a_private_title_is_waiting_for_your_approval_43ca2a")
            content.categoryIdentifier = playbackCategory
        case .phoneJoin:
            content.title = L("join_request_from", approval.title ?? L("join_request_new_phone"))
            content.body = joinHint(approval)
            content.categoryIdentifier = profileCategory
        }
        content.userInfo = ["attempt_id": approval.attemptId, "kind": approval.kind.rawValue]
        if let code = approval.joinCode { content.userInfo["join_code"] = code }
        content.interruptionLevel = .timeSensitive
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "approval-\(approval.attemptId)", content: content, trigger: nil))
    }

    static func cancel(_ attemptId: String) {
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: ["approval-\(attemptId)"])
        center.removePendingNotificationRequests(withIdentifiers: ["approval-\(attemptId)"])
    }
}

/// Handles Allow / Not now from an approval notification.
final class ApprovalNotificationHandler: NSObject, UNUserNotificationCenterDelegate, @unchecked Sendable {
    /// Returns the task that sends the answer, so the notification handler can wait for it: the app may be suspended right after.
    @MainActor static var respond: ((PendingApproval, Bool) -> Task<Void, Never>?)?
    /// Answers the mobile-data question of the relay (Allow this time / Always allow / Don't allow).
    @MainActor static var relayAnswer: ((String) -> Void)?

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        if response.notification.request.content.categoryIdentifier == RelayConsentNotice.category {
            let action = response.actionIdentifier
            await MainActor.run { Self.relayAnswer?(action) }
            return
        }
        let info = response.notification.request.content.userInfo
        guard let attemptId = info["attempt_id"] as? String else { return }
        let kind = ApprovalKind(rawValue: info["kind"] as? String ?? "") ?? .playback
        let joinCode = info["join_code"] as? String
        let allow: Bool
        switch response.actionIdentifier {
        case Approvals.allowAction: allow = true
        case Approvals.denyAction: allow = false
        default: return // tapping the notification just opens the app, where the same request is a card
        }
        let sending = await MainActor.run { Self.respond?(PendingApproval(attemptId: attemptId, kind: kind, joinCode: joinCode), allow) }
        await sending?.value
    }

    /// While the app is open the card shows the request; no second banner.
    /// The mobile-data question has no in-app card, and the app is almost always open when it comes (iOS serves only in the foreground),
    /// so it is shown as a banner.
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        notification.request.content.categoryIdentifier == RelayConsentNotice.category ? [.banner, .sound] : []
    }
}
