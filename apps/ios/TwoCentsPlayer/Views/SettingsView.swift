import SwiftUI
import PlayerCore

struct SettingsView: View {
    @Environment(PlayerStore.self) private var player
    @Environment(\.dismiss) private var dismiss
    @State private var settings = RecommendationSettings()
    @State private var apiKey = ""
    @State private var error: String?
    @State private var loaded = false
    var body: some View {
        NavigationStack {
            Form {
                Section {
                    LabeledContent("版本", value: "1.0.0")
                    LabeledContent("音乐来源", value: "网易云 · 酷我")
                } header: { Text("2Cents Player") }
                Section {
                    TextField("服务地址", text: $settings.endpoint).keyboardType(.URL).textContentType(.URL).accessibilityLabel("推荐服务地址")
                    TextField("模型名称", text: $settings.model).accessibilityLabel("模型名称")
                    SecureField("API Key（可选）", text: $apiKey).accessibilityLabel("推荐服务 API Key")
                } header: { Text("探索电台 · 推荐服务") } footer: {
                    Text("不填写密钥时使用网易云相似歌曲推荐，需要网易云收藏作为种子。配置后，保存并刷新、开启或补充电台时，会将精选收藏、长期偏好、正负反馈与候选歌曲信息发送至你填写的服务。密钥保存在设备 Keychain 中。支持 Chat Completions 格式的 HTTPS 服务。")
                }
                if let error { Section { Text(error).foregroundStyle(RoomTheme.coral) } }
                Section {
                    Text("收藏、最近播放和播放队列保存在此设备。重新打开应用后，点击播放即可继续收听。")
                        .font(.subheadline).foregroundStyle(.secondary)
                } header: { Text("音乐库") }
            }.textInputAutocapitalization(.never).autocorrectionDisabled()
                .scrollContentBackground(.hidden).background(RoomTheme.background)
                .navigationTitle("设置").navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button(player.favorites.isEmpty ? "保存" : "保存并刷新") {
                            do { try player.saveSettings(settings, apiKey: apiKey); dismiss() }
                            catch { self.error = error.localizedDescription }
                        }.disabled(!loaded)
                    }
                }
                .task {
                    guard !loaded else { return }
                    settings = player.settings
                    do { apiKey = try player.loadAPIKey(); loaded = true }
                    catch { self.error = error.localizedDescription }
                }
        }
    }
}
