import CablegramCore
import SwiftUI

/// The credit as a link to the service.
struct MetadataCreditLink: View {
    let credit: MetadataCredit

    var body: some View {
        Link(destination: credit.url) {
            Text(verbatim: credit.text).font(.system(.caption)).foregroundStyle(Color.phoneMuted)
                .underline().multilineTextAlignment(.leading)
        }
    }
}
