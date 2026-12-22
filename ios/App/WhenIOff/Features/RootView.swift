import CoreLocation
import SwiftUI

struct RootView: View {
    @EnvironmentObject private var model: AppModel
    @AppStorage("wio.permissionsSkipped") private var permissionsSkipped = false

    /// 위치만 보면 "항상 허용"을 누르는 순간 화면이 넘어가 알림을 한 번도 묻지 않는다 — 탔음/놓쳤음과 출발 알림이 오지 않는다.
    private var needsPermission: Bool {
        model.locationStatus != .authorizedAlways || model.notificationStatus == .notDetermined
    }

    var body: some View {
        if let error = model.startupError {
            ContentUnavailableView("기록을 열 수 없어요", systemImage: "lock", description: Text(error))
        } else if needsPermission && !permissionsSkipped {
            PermissionView(skip: { permissionsSkipped = true })
        } else {
            TabView {
                NavigationStack { StatusView() }
                    .tabItem { Label("기록", systemImage: "figure.walk") }
                NavigationStack { TripListView() }
                    .tabItem { Label("이력", systemImage: "list.bullet") }
                NavigationStack { SettingsView() }
                    .tabItem { Label("설정", systemImage: "gearshape") }
            }
        }
    }
}
