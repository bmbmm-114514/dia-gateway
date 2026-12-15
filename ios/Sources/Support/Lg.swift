import Foundation

/// 内存日志环（最近 300 行），UI 展示；warning 行以 "! " 开头，供错误日志过滤。
public enum Lg {
    private static let lock = NSLock()
    private static var lines: [String] = []
    private static let maxLines = 300
    private static let timeFmt: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f
    }()

    private static func add(_ s: String) {
        let line = timeFmt.string(from: Date()) + " " + s
        lock.lock()
        lines.append(line)
        if lines.count > maxLines { lines.removeFirst(lines.count - maxLines) }
        lock.unlock()
        NSLog("DiaGW %@", s)
    }

    public static func i(_ s: String) { add("  " + s) }
    public static func w(_ s: String) { add("! " + s) }

    public static func tail() -> String {
        lock.lock(); defer { lock.unlock() }
        return lines.joined(separator: "\n")
    }

    public static func errors() -> String {
        lock.lock(); defer { lock.unlock() }
        return lines.filter { line in
            guard let sp = line.firstIndex(of: " ") else { return false }
            let next = line.index(after: sp)
            return next < line.endIndex && line[next] == "!"
        }.joined(separator: "\n")
    }

    public static func clear() {
        lock.lock(); lines.removeAll(); lock.unlock()
    }

    public static func clearErrors() {
        lock.lock()
        lines.removeAll { line in
            guard let sp = line.firstIndex(of: " ") else { return false }
            let next = line.index(after: sp)
            return next < line.endIndex && line[next] == "!"
        }
        lock.unlock()
    }
}
