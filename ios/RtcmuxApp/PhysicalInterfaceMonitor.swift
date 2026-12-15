import Darwin
import Foundation
import Network
import RtcmuxCore

/// Tracks the active physical network interface (Wi-Fi `en*` / Cellular `pdp_ip*` / Ethernet)
/// while explicitly prohibiting `.other` (where `utun*` VPN tunnels like Proxy Quick / V2Box / Shadowrocket live)
/// and forwards it to the Rust core so all outbound sockets bind via `IP_BOUND_IF` / `IPV6_BOUND_IF`.
final class PhysicalInterfaceMonitor {
    var onInterfaceChange: ((String, UInt32) -> Void)?

    private let monitor = NWPathMonitor(prohibitedInterfaceTypes: [.other, .loopback])
    private let queue = DispatchQueue(label: "ru.rtcmux.net.monitor", qos: .utility)
    private var lastName: String = ""
    private var lastIndex: UInt32 = 0
    private var started = false

    func start() {
        queue.async { [weak self] in
            guard let self = self, !self.started else { return }
            self.started = true
            self.monitor.pathUpdateHandler = { [weak self] path in
                self?.handle(path: path)
            }
            self.monitor.start(queue: self.queue)
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self = self, self.started else { return }
            self.started = false
            self.monitor.cancel()
        }
    }

    private func handle(path: NWPath) {
        let chosen = selectPhysicalInterface(from: path)
        let name = chosen?.name ?? ""
        var index: UInt32 = 0
        if let iface = chosen {
            if iface.index > 0 {
                index = UInt32(iface.index)
            } else {
                index = name.withCString { Darwin.if_nametoindex($0) }
            }
        }

        guard name != lastName || index != lastIndex else { return }
        lastName = name
        lastIndex = index

        name.withCString { cName in
            rtcmux_set_outbound_interface(cName, index)
        }

        if !name.isEmpty {
            let cb = onInterfaceChange
            DispatchQueue.main.async {
                cb?(name, index)
            }
        }
    }

    private func selectPhysicalInterface(from path: NWPath) -> NWInterface? {
        guard path.status == .satisfied else { return nil }
        let physical = path.availableInterfaces.filter { iface in
            guard iface.type == .wiredEthernet || iface.type == .wifi || iface.type == .cellular else {
                return false
            }
            return iface.name.hasPrefix("en") || iface.name.hasPrefix("pdp_ip")
        }
        if let active = physical.first(where: { path.usesInterfaceType($0.type) }) {
            return active
        }
        return physical.first
    }
}
