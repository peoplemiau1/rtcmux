import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit

enum RtcmuxLinkHelper {
    static func extract(from text: String?) -> String? {
        guard let raw = text, let range = raw.range(of: "rtcmux://", options: .caseInsensitive) else {
            return nil
        }
        let tail = raw[range.lowerBound...]
        let stopChars = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\"'<>"))
        let end = tail.unicodeScalars.firstIndex(where: { stopChars.contains($0) }) ?? tail.unicodeScalars.endIndex
        let candidate = String(tail.unicodeScalars[..<end]).trimmingCharacters(in: .whitespacesAndNewlines)
        return candidate.count > "rtcmux://".count ? candidate : nil
    }

    private static let ciContext = CIContext()

    static func generateQR(from string: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(string.utf8)
        filter.correctionLevel = "L"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        guard let cgImage = ciContext.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}

struct LogsOverlayView: View {
    @ObservedObject var store: RtcmuxStore
    let onClose: () -> Void

    @State private var presented = false
    @State private var closing = false
    @State private var dragOffset: CGFloat = 0

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
                .opacity(presented ? 0.72 : 0.0)
                .ignoresSafeArea()
                .onTapGesture { dismiss() }

            VStack(spacing: 0) {
                Capsule(style: .continuous)
                    .fill(Color.white.opacity(0.30))
                    .frame(width: 36, height: 4)
                    .padding(.top, 10)
                    .padding(.bottom, 14)

                HStack {
                    Text("Logs")
                        .font(.system(size: 21, weight: .semibold))
                        .foregroundColor(Theme.onSurface)
                        .padding(.leading, 4)

                    Spacer()

                    M3SheetCloseButton { dismiss() }
                }
                .padding(.bottom, 12)

                HStack(spacing: 8) {
                    Button {
                        Theme.hapticLight()
                        store.copyLogs()
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "doc.on.doc")
                                .font(.system(size: 13, weight: .semibold))
                            Text("Copy logs")
                                .font(.system(size: 13, weight: .semibold))
                        }
                        .foregroundColor(Theme.onSurface)
                        .frame(maxWidth: .infinity)
                        .frame(height: 40)
                        .pillBox(fill: Theme.cardHi, stroke: Theme.outline, radius: 20)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.96))

                    Button {
                        Theme.hapticLight()
                        store.clearLogs()
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "trash")
                                .font(.system(size: 13, weight: .semibold))
                            Text("Clear")
                                .font(.system(size: 13, weight: .semibold))
                        }
                        .foregroundColor(Theme.onSurface)
                        .frame(maxWidth: .infinity)
                        .frame(height: 40)
                        .pillBox(fill: Theme.cardHi, stroke: Theme.outline, radius: 20)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.96))
                }
                .padding(.bottom, 12)

                ScrollViewReader { proxy in
                    ScrollView(showsIndicators: false) {
                        LazyVStack(alignment: .leading, spacing: 3) {
                            ForEach(store.logs) { line in
                                logRow(line)
                                    .id(line.id)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 10)
                    }
                    .frame(height: 320)
                    .pillBox(fill: Theme.term, stroke: Theme.sheetStroke, radius: 18)
                    .onAppear {
                        if let last = store.logs.last {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                    .onChange(of: store.logs.count) { _ in
                        if let last = store.logs.last {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 16)
            .pillBox(fill: Theme.sheet, stroke: Theme.sheetStroke, radius: 28)
            .padding(.horizontal, 10)
            .padding(.bottom, 10)
            .offset(y: presented ? max(0, dragOffset) : 460)
            .opacity(presented ? 1 : 0)
            .gesture(
                DragGesture(minimumDistance: 12)
                    .onChanged { value in
                        if value.translation.height > 0 {
                            dragOffset = value.translation.height
                        }
                    }
                    .onEnded { value in
                        if value.translation.height > 64 || value.predictedEndTranslation.height > 140 {
                            dismiss()
                        } else {
                            withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                                dragOffset = 0
                            }
                        }
                    }
            )
        }
        .onAppear {
            closing = false
            dragOffset = 0
            withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                presented = true
            }
        }
    }

    private func logRow(_ entry: LogEntry) -> some View {
        let msgColor: Color = entry.level == "ERR"
            ? Theme.white
            : (entry.level == "WRN" ? Theme.logWarn : Theme.logInfo)
        let msgWeight: Font.Weight = entry.level == "ERR" ? .bold : .regular

        return (
            Text(entry.time + " ")
                .foregroundColor(Theme.dim)
            + Text("[\(entry.level)] \(entry.text)")
                .foregroundColor(msgColor)
                .fontWeight(msgWeight)
        )
        .font(.system(size: 10.5, design: .monospaced))
        .fixedSize(horizontal: false, vertical: true)
    }

    private func dismiss() {
        guard !closing else { return }
        closing = true
        withAnimation(.easeIn(duration: 0.16)) {
            presented = false
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.17) {
            onClose()
        }
    }
}

struct AddServerOverlayView: View {
    @ObservedObject var store: RtcmuxStore
    let onClose: () -> Void
    let onPasteLink: () -> Void
    let onScanQr: () -> Void
    let onEnterLink: () -> Void
    let onImportFile: () -> Void
    let onShareCurrent: (ProfileEntry) -> Void

    @State private var presented = false
    @State private var closing = false
    @State private var dragOffset: CGFloat = 0

    private var hasClipboardLink: Bool {
        RtcmuxLinkHelper.extract(from: UIPasteboard.general.string) != nil
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
                .opacity(presented ? 0.72 : 0.0)
                .ignoresSafeArea()
                .onTapGesture { dismiss() }

            VStack(spacing: 0) {
                Capsule(style: .continuous)
                    .fill(Color.white.opacity(0.30))
                    .frame(width: 36, height: 4)
                    .padding(.top, 10)
                    .padding(.bottom, 14)

                HStack {
                    Text("Add server")
                        .font(.system(size: 21, weight: .semibold))
                        .foregroundColor(Theme.onSurface)
                        .padding(.leading, 4)

                    Spacer()

                    M3SheetCloseButton { dismiss() }
                }
                .padding(.bottom, 14)

                VStack(spacing: 0) {
                    sheetRow(
                        icon: "doc.on.doc",
                        title: "Paste link",
                        subtitle: hasClipboardLink ? "Clipboard rtcmux:// link ready" : "Import rtcmux:// from clipboard",
                        highlightSub: hasClipboardLink
                    ) {
                        dismiss(then: onPasteLink)
                    }

                    insetDivider

                    sheetRow(
                        icon: "qrcode.viewfinder",
                        title: "Scan QR code",
                        subtitle: "Scan server QR with camera",
                        highlightSub: false
                    ) {
                        dismiss(then: onScanQr)
                    }

                    insetDivider

                    sheetRow(
                        icon: "link",
                        title: "Enter link",
                        subtitle: "Type or paste manually",
                        highlightSub: false
                    ) {
                        dismiss(then: onEnterLink)
                    }

                    insetDivider

                    sheetRow(
                        icon: "doc",
                        title: "Import from file",
                        subtitle: "Load link from .txt or config file",
                        highlightSub: false
                    ) {
                        dismiss(then: onImportFile)
                    }
                }
                .pillBox(fill: Theme.card, stroke: Theme.sheetStroke, radius: 22)

                if let current = store.selectedProfile {
                    sheetRow(
                        icon: "square.and.arrow.up",
                        title: "Share current server",
                        subtitle: "\(current.label) · QR code or link",
                        highlightSub: false
                    ) {
                        dismiss { onShareCurrent(current) }
                    }
                    .pillBox(fill: Theme.card, stroke: Theme.sheetStroke, radius: 22)
                    .padding(.top, 10)
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 16)
            .pillBox(fill: Theme.sheet, stroke: Theme.sheetStroke, radius: 28)
            .padding(.horizontal, 10)
            .padding(.bottom, 10)
            .offset(y: presented ? max(0, dragOffset) : 440)
            .opacity(presented ? 1 : 0)
            .gesture(
                DragGesture(minimumDistance: 12)
                    .onChanged { value in
                        if value.translation.height > 0 {
                            dragOffset = value.translation.height
                        }
                    }
                    .onEnded { value in
                        if value.translation.height > 64 || value.predictedEndTranslation.height > 140 {
                            dismiss()
                        } else {
                            withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                                dragOffset = 0
                            }
                        }
                    }
            )
        }
        .onAppear {
            closing = false
            dragOffset = 0
            withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                presented = true
            }
        }
    }

    private var insetDivider: some View {
        Rectangle()
            .fill(Theme.divider)
            .frame(height: 1)
            .padding(.leading, 64)
            .padding(.trailing, 14)
    }

    private func sheetRow(
        icon: String,
        title: String,
        subtitle: String,
        highlightSub: Bool,
        action: @escaping () -> Void
    ) -> some View {
        Button {
            Theme.hapticLight()
            action()
        } label: {
            HStack(spacing: 12) {
                M3IconBadge(systemName: icon)

                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.system(size: 15, weight: .medium))
                        .foregroundColor(Theme.onSurface)
                    Text(subtitle)
                        .font(.system(size: 12.5, weight: .regular))
                        .foregroundColor(highlightSub ? Theme.onSurface : Theme.muted)
                        .lineLimit(1)
                }

                Spacer(minLength: 8)

                Image(systemName: "chevron.right")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundColor(Theme.muted)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 11)
            .frame(minHeight: 64)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func dismiss(then action: (() -> Void)? = nil) {
        guard !closing else { return }
        closing = true
        withAnimation(.easeIn(duration: 0.16)) {
            presented = false
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.17) {
            onClose()
            action?()
        }
    }
}

struct QrShareOverlayView: View {
    let entry: ProfileEntry
    let onCopy: () -> Void
    let onClose: () -> Void

    @State private var presented = false
    @State private var closing = false
    @State private var dragOffset: CGFloat = 0
    @State private var showActivitySheet = false
    @State private var qrImage: UIImage? = nil

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
                .opacity(presented ? 0.72 : 0.0)
                .ignoresSafeArea()
                .onTapGesture { dismiss() }

            VStack(spacing: 0) {
                Capsule(style: .continuous)
                    .fill(Color.white.opacity(0.30))
                    .frame(width: 36, height: 4)
                    .padding(.top, 10)
                    .padding(.bottom, 14)

                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(entry.label)
                            .font(.system(size: 20, weight: .semibold))
                            .foregroundColor(Theme.onSurface)
                            .lineLimit(1)
                        Text(entry.summary.isEmpty ? "Scan to import server" : entry.summary)
                            .font(.system(size: 12.5, weight: .regular))
                            .foregroundColor(Theme.muted)
                            .lineLimit(1)
                    }
                    .padding(.leading, 4)

                    Spacer(minLength: 8)

                    M3SheetCloseButton { dismiss() }
                }
                .padding(.bottom, 16)

                Group {
                    if let img = qrImage {
                        Image(uiImage: img)
                            .interpolation(.none)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 220, height: 220)
                            .padding(16)
                            .pillBox(fill: Theme.white, stroke: Theme.white, radius: 24)
                    } else {
                        Text("Unable to generate QR")
                            .font(.system(size: 13.5, weight: .medium))
                            .foregroundColor(Theme.muted)
                            .frame(width: 220, height: 220)
                            .pillBox(fill: Theme.card, stroke: Theme.cardStroke, radius: 24)
                    }
                }
                .padding(.bottom, 18)

                HStack(spacing: 8) {
                    Button {
                        Theme.hapticLight()
                        UIPasteboard.general.string = entry.link
                        onCopy()
                    } label: {
                        HStack(spacing: 7) {
                            Image(systemName: "doc.on.doc")
                                .font(.system(size: 14, weight: .semibold))
                            Text("Copy link")
                                .font(.system(size: 13.5, weight: .semibold))
                        }
                        .foregroundColor(Theme.onSurface)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .pillBox(fill: Theme.cardHi, stroke: Theme.outline, radius: 22)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.96))

                    Button {
                        Theme.hapticLight()
                        showActivitySheet = true
                    } label: {
                        HStack(spacing: 7) {
                            Image(systemName: "square.and.arrow.up")
                                .font(.system(size: 14, weight: .semibold))
                            Text("Share")
                                .font(.system(size: 13.5, weight: .semibold))
                        }
                        .foregroundColor(Theme.bg)
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .pillBox(fill: Theme.white, stroke: Theme.white, radius: 22)
                    }
                    .buttonStyle(M3PressStyle(scale: 0.96))
                }
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 18)
            .pillBox(fill: Theme.sheet, stroke: Theme.sheetStroke, radius: 28)
            .padding(.horizontal, 10)
            .padding(.bottom, 10)
            .offset(y: presented ? max(0, dragOffset) : 460)
            .opacity(presented ? 1 : 0)
            .gesture(
                DragGesture(minimumDistance: 12)
                    .onChanged { value in
                        if value.translation.height > 0 {
                            dragOffset = value.translation.height
                        }
                    }
                    .onEnded { value in
                        if value.translation.height > 64 || value.predictedEndTranslation.height > 140 {
                            dismiss()
                        } else {
                            withAnimation(.spring(response: 0.26, dampingFraction: 0.86)) {
                                dragOffset = 0
                            }
                        }
                    }
            )
        }
        .sheet(isPresented: $showActivitySheet) {
            ShareActivitySheet(items: [entry.link])
        }
        .onAppear {
            qrImage = RtcmuxLinkHelper.generateQR(from: entry.link)
            closing = false
            dragOffset = 0
            withAnimation(.spring(response: 0.28, dampingFraction: 0.88)) {
                presented = true
            }
        }
    }

    private func dismiss() {
        guard !closing else { return }
        closing = true
        withAnimation(.easeIn(duration: 0.16)) {
            presented = false
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.17) {
            onClose()
        }
    }
}

struct ShareActivitySheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

struct QrScannerSheet: View {
    let onCode: (String) -> Void
    let onCancel: () -> Void

    var body: some View {
        ZStack(alignment: .top) {
            QrScannerRepresentable(onCode: onCode)
                .ignoresSafeArea()

            VStack {
                HStack {
                    Text("Scan QR code")
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundColor(.white)
                    Spacer()
                    M3SheetCloseButton {
                        onCancel()
                    }
                }
                .padding(.horizontal, 18)
                .padding(.top, 18)

                Spacer()

                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .stroke(Color.white.opacity(0.8), lineWidth: 2)
                    .frame(width: 230, height: 230)

                Spacer()

                Text("Point camera at an rtcmux:// QR code")
                    .font(.system(size: 13.5, weight: .medium))
                    .foregroundColor(Theme.onSurface)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .pillBox(fill: Theme.sheet.opacity(0.88), stroke: Theme.btnStroke, radius: 20)
                    .padding(.bottom, 34)
            }
        }
        .background(Color.black.ignoresSafeArea())
    }
}

private struct QrScannerRepresentable: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    func makeUIViewController(context: Context) -> QrScannerViewController {
        let vc = QrScannerViewController()
        vc.onCode = onCode
        return vc
    }

    func updateUIViewController(_ uiViewController: QrScannerViewController, context: Context) {}
}

private final class QrScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var didEmit = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black

        let status = AVCaptureDevice.authorizationStatus(for: .video)
        if status == .authorized {
            setupCapture()
        } else if status == .notDetermined {
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    if granted {
                        self?.setupCapture()
                    } else {
                        self?.showFallbackMessage("Camera access denied.\nEnable Camera in Settings.")
                    }
                }
            }
        } else {
            showFallbackMessage("Camera access denied.\nEnable Camera in Settings.")
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if session.isRunning {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.session.stopRunning()
            }
        }
    }

    private func setupCapture() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device),
              session.canAddInput(input) else {
            showFallbackMessage("Camera unavailable on this device.")
            return
        }
        session.addInput(input)

        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else {
            showFallbackMessage("QR scanner unavailable.")
            return
        }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        if output.availableMetadataObjectTypes.contains(.qr) {
            output.metadataObjectTypes = [.qr]
        }

        let preview = AVCaptureVideoPreviewLayer(session: session)
        preview.videoGravity = .resizeAspectFill
        preview.frame = view.bounds
        view.layer.insertSublayer(preview, at: 0)
        previewLayer = preview

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.session.startRunning()
        }
    }

    private func showFallbackMessage(_ text: String) {
        let label = UILabel()
        label.text = text
        label.textColor = UIColor(white: 0.72, alpha: 1.0)
        label.font = .systemFont(ofSize: 14, weight: .medium)
        label.numberOfLines = 0
        label.textAlignment = .center
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([
            label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            label.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            label.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 32),
            label.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -32)
        ])
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !didEmit,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              obj.type == .qr,
              let value = obj.stringValue else { return }
        didEmit = true
        session.stopRunning()
        Theme.hapticLight()
        onCode?(value)
    }
}
