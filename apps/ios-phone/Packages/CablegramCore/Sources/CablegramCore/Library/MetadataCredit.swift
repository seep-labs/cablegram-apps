import Foundation

/// The services the server gets titles, summaries and artwork from. Both ask for a credit in the app; TheTVDB also asks
/// for a direct link where its data is shown. The wording is theirs, so it is not translated.
public enum MetadataCredit: CaseIterable, Sendable {
    case theTVDB, tmdb

    public var text: String {
        switch self {
        case .theTVDB: "Metadata provided by TheTVDB. Please consider adding missing information or subscribing."
        case .tmdb: "This product uses the TMDB API but is not endorsed or certified by TMDB."
        }
    }

    public var url: URL {
        switch self {
        case .theTVDB: URL(string: "https://thetvdb.com")!
        case .tmdb: URL(string: "https://www.themoviedb.org")!
        }
    }

    private var imageHost: String {
        switch self {
        case .theTVDB: "artworks.thetvdb.com"
        case .tmdb: "image.tmdb.org"
        }
    }

    /// Where our server keeps its copies of the service's images.
    private var serverPath: String {
        switch self {
        case .theTVDB: "/api/artwork/tvdb/"
        case .tmdb: "/api/artwork/tmdb/"
        }
    }

    /// The service a title came from, by its artwork's address: the service's own, or the server's copy of it.
    /// Nil for the user's own cover or none.
    public static func of(_ imageUrls: String?...) -> MetadataCredit? {
        for case let url? in imageUrls {
            guard let address = URL(string: url) else { continue }
            let host = address.host?.lowercased()
            if let credit = allCases.first(where: { $0.imageHost == host || address.path.hasPrefix($0.serverPath) }) { return credit }
        }
        return nil
    }
}
