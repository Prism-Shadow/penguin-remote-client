import Foundation

@main
enum UpdatePolicyTests {
    static func main() throws {
        let system = OperatingSystemVersion(majorVersion: 17, minorVersion: 1, patchVersion: 0)
        func evaluate(_ local: String, _ remote: String, minimum: String = "17.0",
                      bundle: String = "ooo.penguin.remote") throws -> UpdatePolicy.Result {
            let data = Data("""
            {"resultCount":1,"results":[{"trackId":6843965446,"bundleId":"\(bundle)",
            "version":"\(remote)","minimumOsVersion":"\(minimum)"}]}
            """.utf8)
            return try UpdatePolicy.evaluate(data, installed: local, system: system)
        }

        let same = try evaluate("1.0.0", "1.0")
        let older = try evaluate("1.0.1", "1.0")
        let newer = try evaluate("1.0.9", "1.0.10")
        let unsupported = try evaluate("1.0.9", "1.0.10", minimum: "17.1.1")
        precondition(same == .current && older == .current)
        precondition(newer == .available("1.0.10"))
        precondition(unsupported == .requiresSystem("17.1.1"))
        for invalid in ["", "1..1", "1.2.3.4", "3beta", "-1.1"] {
            precondition((try? evaluate("1", invalid)) == nil)
        }
        precondition((try? evaluate("1", "2", bundle: "another.app")) == nil)
        let empty = Data(#"{"resultCount":0,"results":[]}"#.utf8)
        precondition((try? UpdatePolicy.evaluate(empty, installed: "1", system: system)) == nil)
        precondition(UpdatePolicy.recent(1, now: 86400, interval: 86400))
        precondition(!UpdatePolicy.recent(1, now: 86401, interval: 86400))
        precondition(!UpdatePolicy.recent(20, now: 10, interval: 1800))
        print("Update policy tests passed")
    }
}
