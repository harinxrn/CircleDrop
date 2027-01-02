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

            // Keep tabs mounted underneath pushed routes so transitions never blink or flash.
            tabsScaffold
                .zIndex(0)
                .scaleEffect(controller.route == .tabs ? 1.0 : 0.96)
                .opacity(controller.route == .tabs ? 1.0 : 0.35)
                .allowsHitTesting(controller.route == .tabs)

            if controller.route == .pairDiscovery {
                PairDiscoveryView(controller: controller)
                    .background(CDColor.canvas.ignoresSafeArea())
                    .transition(.move(edge: .trailing))
                    .zIndex(1)
            }

            if controller.route == .pairCompare {
                PairCompareView(controller: controller)
                    .background(CDColor.canvas.ignoresSafeArea())
                    .transition(.move(edge: .trailing))
                    .zIndex(2)
            }

            if controller.route == .pairPin {
                PairPinView(controller: controller)
                    .background(CDColor.canvas.ignoresSafeArea())
                    .transition(.move(edge: .trailing))
                    .zIndex(3)
            }

            if controller.route == .transfer {
                TransferFocusView(controller: controller, onSendMore: { showingFilePicker = true })
                    .background(CDColor.canvas.ignoresSafeArea())
                    .transition(.move(edge: .bottom))
                    .zIndex(4)
            }

            if let device = controller.detailDevice {
                DeviceDetailOverlay(
                    device: device,
                    onDismiss: {
                        withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) {
                            controller.detailDevice = nil
                        }
                    },
                    onForget: {
                        withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) {
                            controller.forgetPairedDevice(device)
                        }
                    }
                )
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
        .animation(.spring(response: 0.36, dampingFraction: 0.88), value: controller.route)
        .animation(.spring(response: 0.32, dampingFraction: 0.86), value: controller.detailDevice?.id)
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
        ZStack {
            HomeView(controller: controller, onPickFiles: { showingFilePicker = true })
                .opacity(controller.activeTab == .home ? 1 : 0)
                .offset(y: controller.activeTab == .home ? 0 : 6)
                .allowsHitTesting(controller.activeTab == .home)

            HistoryView(controller: controller)
                .opacity(controller.activeTab == .history ? 1 : 0)
                .offset(y: controller.activeTab == .history ? 0 : 6)
                .allowsHitTesting(controller.activeTab == .history)

            SettingsView(controller: controller)
                .opacity(controller.activeTab == .settings ? 1 : 0)
                .offset(y: controller.activeTab == .settings ? 0 : 6)
                .allowsHitTesting(controller.activeTab == .settings)
        }
        .animation(.spring(response: 0.28, dampingFraction: 0.88), value: controller.activeTab)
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
