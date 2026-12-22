import CablegramCore
import SwiftUI

/// An account made with Telegram has no email. Adding one (an address, then the code mailed to it) lets the person get
/// back in without Telegram and receive account mail. Port of `AccountEmail.kt`.
struct AddEmailForm: View {
    let viewModel: PhoneViewModel
    @State private var email = ""
    @State private var code = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let sentTo = viewModel.addEmailSentTo {
                PhoneTextField(label: L("ui_code_340f46"), text: $code, supporting: L("add_email_code_sent", sentTo),
                               keyboard: .numberPad, contentType: .oneTimeCode, leftToRight: true, id: "add_email_code")
                    .onChange(of: code) { _, new in code = String(new.filter(\.isNumber).prefix(6)) }
                Button { viewModel.verifyAddEmail(code) } label: { Text(key: "add_email_confirm") }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(code.count != 6 || viewModel.addEmailBusy)
                    .accessibilityIdentifier("add_email_confirm")
                Button { code = ""; viewModel.changeAddEmailAddress() } label: { Text(key: "ui_use_a_different_email_b73370").frame(maxWidth: .infinity) }
                    .buttonStyle(AccentTextButtonStyle())
                    .disabled(viewModel.addEmailBusy)
            } else {
                let canSend = email.trimmingCharacters(in: .whitespaces).contains("@") && !viewModel.addEmailBusy
                PhoneTextField(label: L("ui_email_address_f2488f"), text: $email, keyboard: .emailAddress, contentType: .emailAddress,
                               onSubmit: { if canSend { viewModel.startAddEmail(email) } }, id: "add_email_address")
                Button { viewModel.startAddEmail(email) } label: { Text(key: "ui_email_me_a_code_88d420") }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(!canSend)
                    .accessibilityIdentifier("add_email_send")
            }
            if let note = viewModel.addEmailMessage { StatusNote(message: note) }
        }
    }
}

/// Account settings: the email section for an account that has none.
struct AddEmailSection: View {
    let viewModel: PhoneViewModel

    var body: some View {
        if viewModel.accountHasEmail == false {
            SectionCard(title: L("add_email_title")) {
                Text(key: "add_email_body").font(PhoneFont.bodyMedium).foregroundStyle(Color.phoneMuted)
                AddEmailForm(viewModel: viewModel)
            }
        }
    }
}

/// Right after signing in to an account without an email, once: suggest adding one.
struct AddEmailSuggestionSheet: View {
    let viewModel: PhoneViewModel

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                ScreenHeading(title: L("add_email_title"), subtitle: L("add_email_body"))
                AddEmailForm(viewModel: viewModel)
                Button { viewModel.addEmailSuggested = false } label: { Text(key: "add_email_not_now").frame(maxWidth: .infinity) }
                    .buttonStyle(AccentTextButtonStyle())
                    .accessibilityIdentifier("add_email_not_now")
            }
            .padding(28)
        }
        .phoneScreenBackground()
        .presentationDetents([.medium, .large])
    }
}
