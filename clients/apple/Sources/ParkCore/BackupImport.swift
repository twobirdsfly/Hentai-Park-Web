import Foundation

// Stage a regular file while its provider grants access. Never hand an external
// path (or a symlink in place of a document) to the native restore transaction.
enum BackupImportFile {
    static func withSnapshot<T>(from selected: URL, _ body: (URL) throws -> T) throws -> T {
        guard selected.isFileURL, selected.pathExtension.lowercased() == "parkbak" else {
            throw CocoaError(.fileReadInvalidFileName)
        }
        let files = FileManager.default
        let directory = files.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try files.createDirectory(at: directory, withIntermediateDirectories: false,
                                  attributes: [.posixPermissions: 0o700])
        defer { try? files.removeItem(at: directory) }
        let local = directory.appendingPathComponent("restore.parkbak")
        func copyRegularFile(_ original: URL) throws {
            let values = try original.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
            guard values.isRegularFile == true, values.isSymbolicLink != true else {
                throw CocoaError(.fileReadInvalidFileName)
            }
            try files.copyItem(at: original, to: local)
        }
        #if os(iOS) || os(macOS)
        let scoped = selected.startAccessingSecurityScopedResource()
        do {
            defer { if scoped { selected.stopAccessingSecurityScopedResource() } }
            var coordinationError: NSError?
            var copyResult: Result<Void, Error>?
            NSFileCoordinator().coordinate(readingItemAt: selected, options: .withoutChanges,
                                           error: &coordinationError) { readable in
                copyResult = Result { try copyRegularFile(readable) }
            }
            if let coordinationError { throw coordinationError }
            guard let copyResult else { throw CocoaError(.fileReadUnknown) }
            try copyResult.get()
        }
        #else
        try copyRegularFile(selected)
        #endif
        return try body(local)
    }
}

extension ProgressSession {
    #if os(iOS) || os(macOS)
    /// The caller obtains confirmation before invoking this method. Missing
    /// plugin suggestions are returned as data; no plugin URL is installed.
    public func restoreBackup(from url: URL, library: SourceLibrary) async throws -> [RestoredSource] {
        try await restoreBackup(from: url, library: library, browser: SiteCookieRecovery())
    }
    #endif

    func restoreBackup(from url: URL, library: SourceLibrary, browser: RecoveryBrowser) async throws -> [RestoredSource] {
        let missing = try await run { store, request in
            try BackupImportFile.withSnapshot(from: url) { local in
                let polyfills = try String(contentsOf: library.resources.appendingPathComponent("park_polyfills.js"),
                                           encoding: .utf8)
                return try store.restoreBackup(file: local.path, polyfills: polyfills,
                                               browser: browser, request: request)
            }
        }
        await MainActor.run {
            let center = NotificationCenter.default
            center.post(name: .parkReaderModeChanged, object: nil)
            center.post(name: .parkHistoryChanged, object: nil)
            center.post(name: .parkHomeSiteVisibilityChanged, object: nil)
        }
        await Self.favoritesChanged([])
        return missing
    }
}
