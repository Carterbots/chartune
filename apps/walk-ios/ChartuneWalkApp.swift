import SwiftUI

/// chartune Walk — 城市是唱片，你是唱针。
/// Dark, eyes-free-first UI (docs/architecture.md §5.1/5.2): the phone is a
/// departure board, not the destination.
@main
struct ChartuneWalkApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
                .preferredColorScheme(.dark)
        }
    }
}
