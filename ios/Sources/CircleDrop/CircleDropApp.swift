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

            Group {
                switch controller.route {
                case .tabs:
                    tabsScaffold
                        .transition(.opacity)
                case .pairDiscovery:
                    PairDiscoveryView(controller: controller)
                        .transition(.asymmetric(insertion: .move(edge: .trailing).combined(with: .opacity), removal: .opacity))
                case .pairCompare:
                    PairCompareView(controller: controller)
                        .transition(.asymmetric(insertion: .move(edge: .trailing).combined(with: .opacity), removal: .opacity))
                case .pairPin:
                    PairPinView(controller: controller)
                        .transition(.asymmetric(insertion: .move(edge: .trailing).combined(with: .opacity), removal: .opacity))
                case .transfer:
                    TransferFocusView(controller: controller, onSendMore: { showingFilePicker = true })
                        .transition(.move(edge: .bottom).combined(with: .opacity))
                }
            }
            .animation(.spring(response: 0.34, dampingFraction: 0.86), value: controller.route)

            if let device = controller.detailDevice {
                DeviceDetailOverlay(
                    device: device,
                    onDismiss: {
                        withAnimation(.spring(response: 0.3, dampingFraction: 0.86)) {
                            controller.detailDevice = nil
                        }
                    },
                    onForget: {
                        withAnimation(.spring(response: 0.3, dampingFraction: 0.86)) {
                            controller.forgetPairedDevice(device)
                        }
                    }
                )
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .zIndex(10)
            }

            if let incoming = controller.incomingPairRequest {
                IncomingPairOverlay(
                    request: incoming,
                    onAccept: {
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.82)) {
                            controller.acceptIncomingPair()
                        }
                    },
                    onReject: {
                        withAnimation(.spring(response: 0.28, dampingFraction: 0.82)) {
                            controller.rejectIncomingPair()
                        }
                    }
                )
                .transition(.scale(scale: 0.94).combined(with: .opacity))
                .zIndex(20)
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
                        .padding(.bottom, 96)
                }
                .allowsHitTesting(false)
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .zIndex(30)
            }
        }
        .animation(.spring(response: 0.32, dampingFraction: 0.84), value: controller.detailDevice?.id)
        .animation(.spring(response: 0.3, dampingFraction: 0.82), value: controller.incomingPairRequest?.id)
        .animation(.spring(response: 0.28, dampingFraction: 0.82), value: controller.noticeBanner)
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
