import SwiftUI
import PlayerCore

@main
struct TwoCentsPlayerApp: App {
    @State private var player: PlayerStore
    @Environment(\.scenePhase) private var phase

    init() {
        #if DEBUG
        if ProcessInfo.processInfo.arguments.contains("--ui-testing") {
            let url = FileManager.default.temporaryDirectory.appendingPathComponent("two-cents-ui-tests/library.json")
            if ProcessInfo.processInfo.arguments.contains("--reset-library") { try? FileManager.default.removeItem(at: url) }
            _player = State(initialValue: PlayerStore(music: PreviewMusicService(), storage: LibraryStore(url: url),
                keychain: KeychainStore(service: "com.twocents.player.ui-tests"), defaults: UserDefaults(suiteName: "com.twocents.player.ui-tests")!))
            return
        }
        #endif
        _player = State(initialValue: PlayerStore())
    }

    var body: some Scene {
        WindowGroup {
            RootView().environment(player).tint(RoomTheme.mint).preferredColorScheme(.dark)
                .task { player.restoreRadioIfNeeded() }
                .onChange(of: phase) { _, phase in if phase != .active { player.persist() } }
        }
    }
}
