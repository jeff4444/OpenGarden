/*
    OpenGarden: one garden for your Android phones, Macs and earbuds.
    Copyright (C) 2026 OpenGarden contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

import AppKit
import SQLite3

/// Reads an SQLite database, only ever read only: the Messages database (~/Library/Messages/chat.db)
/// for iMessage on other devices' pages. The app says what to read, in SQL; this runs it and hands
/// back the rows, with Messages' archived texts ("attributedBody") turned into plain text.
enum Database {
    private final class Connection {
        let handle: OpaquePointer
        let turn = DispatchQueue(label: "opengarden.native.sqlite")
        init(_ handle: OpaquePointer) { self.handle = handle }
    }

    private static var open: [String: Connection] = [:]
    private static let lock = NSLock()
    private static let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    static func register() {
        Pages.on("sqlite.query") { ask, answer in
            guard let path = Pages.string(ask, "path"), let sql = Pages.string(ask, "sql") else {
                answer(["error": "failed"])
                return
            }
            let decode = Set((ask["decode"] as? [String]) ?? [])
            answer(query(path, sql, (ask["args"] as? [Any]) ?? [], decode))
        }
    }

    /// Why a file can't be read: "denied" when macOS keeps it from this app (Full Disk Access), "missing" when it isn't there.
    static func access(_ path: String) -> String? {
        let fd = Darwin.open(path, O_RDONLY)
        if fd >= 0 {
            Darwin.close(fd)
            return nil
        }
        switch errno {
        case EPERM, EACCES: return "denied"
        case ENOENT, ENOTDIR: return "missing"
        default: return "failed"
        }
    }

    private static func connection(_ path: String) -> Connection? {
        lock.lock()
        defer { lock.unlock() }
        if let found = open[path] { return found }
        var handle: OpaquePointer?
        guard sqlite3_open_v2(path, &handle, SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX, nil) == SQLITE_OK, let handle else {
            sqlite3_close(handle)
            return nil
        }
        sqlite3_busy_timeout(handle, 2000)
        sqlite3_exec(handle, "PRAGMA query_only = 1", nil, nil, nil)
        let made = Connection(handle)
        open[path] = made
        return made
    }

    private static func forget(_ path: String) {
        lock.lock()
        defer { lock.unlock() }
        if let found = open.removeValue(forKey: path) { found.turn.sync { _ = sqlite3_close_v2(found.handle) } }
    }

    private static func query(_ path: String, _ sql: String, _ args: [Any], _ decode: Set<String>) -> Message {
        if let why = access(path) { return ["error": why] }
        guard let connection = connection(path) else { return ["error": "failed"] }
        let answer: Message = connection.turn.sync {
            let db = connection.handle
            var statement: OpaquePointer?
            guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK, let statement else {
                return ["error": "failed", "why": String(cString: sqlite3_errmsg(db))]
            }
            defer { sqlite3_finalize(statement) }
            for (index, arg) in args.enumerated() { bind(statement, Int32(index + 1), arg) }
            let count = sqlite3_column_count(statement)
            let columns = (0..<count).map { String(cString: sqlite3_column_name(statement, $0)) }
            var rows: [[Any]] = []
            while true {
                let step = sqlite3_step(statement)
                if step == SQLITE_DONE { break }
                guard step == SQLITE_ROW else {
                    return ["error": step == SQLITE_BUSY || step == SQLITE_LOCKED ? "busy" : "failed", "why": String(cString: sqlite3_errmsg(db))]
                }
                rows.append((0..<count).map { value(statement, $0, decode.contains(columns[Int($0)])) })
            }
            return ["columns": columns, "rows": rows]
        }
        // A database that went away or changed under it is opened afresh next time.
        if answer["error"] as? String == "failed" { forget(path) }
        return answer
    }

    private static func bind(_ statement: OpaquePointer, _ index: Int32, _ arg: Any) {
        switch arg {
        case let text as String:
            sqlite3_bind_text(statement, index, text, -1, transient)
        case let number as NSNumber:
            if CFNumberIsFloatType(number) { sqlite3_bind_double(statement, index, number.doubleValue) } else { sqlite3_bind_int64(statement, index, number.int64Value) }
        default:
            sqlite3_bind_null(statement, index)
        }
    }

    private static func value(_ statement: OpaquePointer, _ column: Int32, _ decode: Bool) -> Any {
        switch sqlite3_column_type(statement, column) {
        case SQLITE_INTEGER:
            return NSNumber(value: sqlite3_column_int64(statement, column))
        case SQLITE_FLOAT:
            return NSNumber(value: sqlite3_column_double(statement, column))
        case SQLITE_TEXT:
            guard let text = sqlite3_column_text(statement, column) else { return NSNull() }
            return String(cString: text)
        case SQLITE_BLOB:
            let size = Int(sqlite3_column_bytes(statement, column))
            guard size > 0, let bytes = sqlite3_column_blob(statement, column) else { return NSNull() }
            let data = Data(bytes: bytes, count: size)
            guard decode else { return data.base64EncodedString() }
            guard let text = Typedstream.text(data) else { return NSNull() }
            return text
        default:
            return NSNull()
        }
    }
}

/// The text in an archived NSAttributedString, as Messages keeps newer texts (NSArchiver's
/// "typedstream" format). It is read by hand rather than unarchived: unarchiving bytes that aren't
/// what they claim to be would stop the whole process, and only the text is wanted.
enum Typedstream {
    static func text(_ data: Data) -> String? {
        let bytes = [UInt8](data)
        // The string's class is named, then its type ("+": bytes), its length and its UTF-8.
        if let at = find(bytes, "NSString"), let text = string(bytes, from: at + 8, within: 16) { return text }
        if let at = find(bytes, "NSMutableString"), let text = string(bytes, from: at + 15, within: 32) { return text }
        return nil
    }

    private static func find(_ bytes: [UInt8], _ marker: String) -> Int? {
        let wanted = Array(marker.utf8)
        guard bytes.count >= wanted.count else { return nil }
        for start in 0...(bytes.count - wanted.count) where bytes[start] == wanted[0] {
            if Array(bytes[start..<(start + wanted.count)]) == wanted { return start }
        }
        return nil
    }

    private static func string(_ bytes: [UInt8], from: Int, within: Int) -> String? {
        var at = from
        let stop = min(bytes.count, from + within)
        while at < stop, bytes[at] != 0x2B { at += 1 }
        guard at < stop, at + 1 < bytes.count else { return nil }
        at += 1
        var length: Int
        switch bytes[at] {
        case 0x81:
            guard at + 2 < bytes.count else { return nil }
            length = Int(bytes[at + 1]) | Int(bytes[at + 2]) << 8
            at += 3
        case 0x82:
            guard at + 4 < bytes.count else { return nil }
            length = Int(bytes[at + 1]) | Int(bytes[at + 2]) << 8 | Int(bytes[at + 3]) << 16 | Int(bytes[at + 4]) << 24
            at += 5
        case 0x00...0x7F:
            length = Int(bytes[at])
            at += 1
        default:
            return nil
        }
        guard length >= 0, at + length <= bytes.count else { return nil }
        return String(decoding: bytes[at..<(at + length)], as: UTF8.self)
    }
}

/// Watches files for changes (the Messages database and its write-ahead log) and says
/// "file.changed" with the tag the app gave, once things settle. A file that is replaced is
/// followed to its new self.
enum Watch {
    private static var watching: [String: [DispatchSourceFileSystemObject]] = [:]
    private static var saying: Set<String> = []

    static func register() {
        Bridge.on("file.watch") { ask, answer in
            guard let tag = Pages.string(ask, "tag"), let paths = ask["paths"] as? [String] else {
                answer(["error": "failed"])
                return
            }
            stop(tag)
            watching[tag] = []
            for path in paths { follow(tag, path) }
            answer(["watching": watching[tag]?.count ?? 0])
        }
        Bridge.on("file.unwatch") { ask, answer in
            if let tag = Pages.string(ask, "tag") { stop(tag) }
            answer([:])
        }
    }

    private static func stop(_ tag: String) {
        for source in watching.removeValue(forKey: tag) ?? [] { source.cancel() }
    }

    private static func follow(_ tag: String, _ path: String) {
        guard watching[tag] != nil else { return }
        let fd = Darwin.open(path, O_EVTONLY)
        guard fd >= 0 else {
            // Not there yet (a log is made when it's first written): look again shortly.
            DispatchQueue.main.asyncAfter(deadline: .now() + 2) { follow(tag, path) }
            return
        }
        let source = DispatchSource.makeFileSystemObjectSource(fileDescriptor: fd, eventMask: [.write, .extend, .delete, .rename, .revoke], queue: .main)
        source.setEventHandler { [weak source] in
            guard let source else { return }
            changedSoon(tag)
            if !source.data.isDisjoint(with: [.delete, .rename, .revoke]) {
                source.cancel()
                watching[tag]?.removeAll { $0 === source }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { follow(tag, path) }
            }
        }
        source.setCancelHandler { Darwin.close(fd) }
        watching[tag]?.append(source)
        source.resume()
    }

    private static func changedSoon(_ tag: String) {
        guard !saying.contains(tag) else { return }
        saying.insert(tag)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
            saying.remove(tag)
            if watching[tag] != nil { Bridge.say("file.changed", ["tag": tag]) }
        }
    }
}

/// Sends through the Messages app, exactly as if typed there: text and files, to a conversation
/// it already has (by its id in the database) or to one address. macOS asks the person, the first
/// time, to let OpenGarden control Messages. What is sent is handed to a fixed script as its
/// arguments, never written into the script itself.
enum MessagesApp {
    private static let source = """
    on send_to_chat(chatId, theText, theFiles)
        tell application "Messages"
            set theChat to chat id chatId
            repeat with i from 1 to count of theFiles
                set theFile to (POSIX file (item i of theFiles)) as alias
                send theFile to theChat
            end repeat
            if theText is not "" then send theText to theChat
        end tell
    end send_to_chat

    on send_to_address(theAddress, theText, theFiles)
        tell application "Messages"
            set theAccount to 1st account whose service type = iMessage
            set thePerson to participant theAddress of theAccount
            repeat with i from 1 to count of theFiles
                set theFile to (POSIX file (item i of theFiles)) as alias
                send theFile to thePerson
            end repeat
            if theText is not "" then send theText to thePerson
        end tell
    end send_to_address
    """

    private static var script: NSAppleScript?

    // The Apple event that calls a handler in a script by name ('ascr'/'psbr', its name in 'snam').
    private static let appleScriptSuite: AEEventClass = 0x6173_6372
    private static let subroutineEvent: AEEventID = 0x7073_6272
    private static let subroutineName: AEKeyword = 0x736E_616D
    private static let directObject: AEKeyword = 0x2D2D_2D2D

    static func register() {
        // NSAppleScript runs on the main thread, where commands are given.
        Bridge.on("messages.send") { ask, answer in
            let chat = Pages.string(ask, "chat")
            let address = Pages.string(ask, "to")
            guard chat != nil || address != nil else {
                answer(["error": "failed"])
                return
            }
            answer(send(chat: chat, address: address, text: Pages.string(ask, "text") ?? "", files: (ask["files"] as? [String]) ?? []))
        }
    }

    private static func send(chat: String?, address: String?, text: String, files: [String]) -> Message {
        if script == nil {
            let made = NSAppleScript(source: source)
            var error: NSDictionary?
            guard made?.compileAndReturnError(&error) == true else { return ["error": "failed"] }
            script = made
        }
        guard let script else { return ["error": "failed"] }
        let event = NSAppleEventDescriptor(eventClass: appleScriptSuite, eventID: subroutineEvent, targetDescriptor: NSAppleEventDescriptor.currentProcess(), returnID: AEReturnID(kAutoGenerateReturnID), transactionID: AETransactionID(kAnyTransactionID))
        event.setDescriptor(NSAppleEventDescriptor(string: chat != nil ? "send_to_chat" : "send_to_address"), forKeyword: subroutineName)
        let fileList = NSAppleEventDescriptor.list()
        for (index, file) in files.enumerated() { fileList.insert(NSAppleEventDescriptor(string: file), at: index + 1) }
        let arguments = NSAppleEventDescriptor.list()
        arguments.insert(NSAppleEventDescriptor(string: chat ?? address ?? ""), at: 1)
        arguments.insert(NSAppleEventDescriptor(string: text), at: 2)
        arguments.insert(fileList, at: 3)
        event.setDescriptor(arguments, forKeyword: directObject)
        var error: NSDictionary?
        script.executeAppleEvent(event, error: &error)
        if let error {
            let code = (error[NSAppleScript.errorNumber] as? NSNumber)?.intValue ?? 0
            // -1743: the person hasn't let OpenGarden control Messages. -1728: no such conversation or person.
            return ["error": code == -1743 ? "denied" : code == -1728 ? "missing" : "failed", "code": code]
        }
        return ["sent": true]
    }
}
