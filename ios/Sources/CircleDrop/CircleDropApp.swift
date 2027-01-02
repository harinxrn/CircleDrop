import CircleDropCore
import SwiftUI

@main
public struct CircleDropApp: App {
    @State private var controller = CircleDropController()

    public init() {}

    public var body: some Scene {
        WindowGroup {
            RootContainerView(controller: controller)
                .preferredColorScheme(.dark)
        }
    }
}

public struct RootContainerView: View {
    @Bindable public var controller: CircleDropController
    @State private var showingFilePicker = false

    public init(controller: CircleDropController) {
        self.controller = controller
    }

    public var body: some View {
        ZStack {
            CDColor.canvas.ignoresSafeArea()

            switch controller.route {
            case .tabs:
                tabsScaffold
            case .pairDiscovery:
                PairDiscoveryView(controller: controller)
            case .pairCompare:
                PairCompareView(controller: controller)
            case .pairPin:
                PairPinView(controller: controller)
            case .transfer:
                TransferFocusView(controller: controller, onSendMore: { showingFilePicker = true })
            }

            if let device = controller.detailDevice {
                DeviceDetailOverlay(
                    device: device,
                    onDismiss: { controller.detailDevice = nil },
                    onForget: { controller.forgetPairedDevice(device) }
                )
                .transition(.opacity)
            }

            if let incoming = controller.incomingPairRequest {
                IncomingPairOverlay(
                    request: incoming,
                    onAccept: { controller.acceptIncomingPair() },
                    onReject: { controller.rejectIncomingPair() }
                )
                .transition(.opacity)
            }

            if let notice = controller.noticeBanner {
                VStack {
                    Spacer()
                    Text(notice)
                        .font(CDType.secondary)
                        .foregroundStyle(CDColor.textPrimary)
                        .padding(.horizontal, 18)
                        .padding(.vertical, 12)
                        .background(
                            RoundedRectangle(cornerRadius: 12, style: .continuous)
                                .fill(CDColor.surface1)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                                        .stroke(CDColor.strongBorder, lineWidth: 1)
                                )
                        )
                        .padding(.bottom, 92)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
            }
        }
        .fileImporter(
            isPresented: $showingFilePicker,
            allowedContentTypes: [.item],
            allowsMultipleSelection: true
        ) { result in
            if case .success(let urls) = result, !urls.isEmpty {
                controller.sendFiles(urls)
            }
        }
    }

    private var tabsScaffold: some View {
        Group {
            switch controller.activeTab {
            case .home:
                HomeView(controller: controller, onPickFiles: { showingFilePicker = true })
            case .history:
                HistoryView(controller: controller)
            case .settings:
                SettingsView(controller: controller)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            FloatingTabBar(activeTab: $controller.activeTab)
                .background(
                    LinearGradient(
                        colors: [CDColor.canvas.opacity(0), CDColor.canvas.opacity(0.92), CDColor.canvas],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .ignoresSafeArea(edges: .bottom)
                )
        }
    }
}
