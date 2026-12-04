import Foundation
import Darwin

enum NetworkHelper {
    static func localIPv4Address() -> String? {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else {
            return nil
        }
        defer { freeifaddrs(ifaddr) }

        var fallbackIP: String?
        var ptr = firstAddr
        while true {
            let interface = ptr.pointee
            let addrFamily = interface.ifa_addr?.pointee.sa_family
            let flags = Int32(interface.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0

            if isUp && !isLoopback && addrFamily == UInt8(AF_INET),
               let namePtr = interface.ifa_name,
               let addr = interface.ifa_addr {
                let name = String(cString: namePtr)
                var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len),
                               &hostname, socklen_t(hostname.count),
                               nil, 0, NI_NUMERICHOST) == 0 {
                    let ip = String(cString: hostname)
                    // Prefer en0 (primary Wi-Fi on MacBooks)
                    if name == "en0" {
                        return ip
                    }
                    if name.hasPrefix("en") && fallbackIP == nil {
                        fallbackIP = ip
                    }
                }
            }
            guard let next = interface.ifa_next else { break }
            ptr = next
        }
        return fallbackIP
    }

    static var localHostName: String {
        let host = ProcessInfo.processInfo.hostName
        if host.hasSuffix(".local") {
            return host
        }
        return "\(host).local"
    }
}
