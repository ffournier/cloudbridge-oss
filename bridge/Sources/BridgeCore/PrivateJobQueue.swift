// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// Bounded admission for private relay jobs (docs/api-reference.md §5a) on the Mac.
///
/// Opening the Hidden album asks for the list and then every visible thumbnail at once; the hub hands up to 20 private
/// jobs to the connector in one poll and the connector starts them together. At most `maxRunning` jobs read PhotoKit at
/// the same time; the rest wait in a FIFO queue of at most `maxWaiting` jobs, each for at most `waitTimeout` seconds
/// (well inside the hub's relay timeout, `CB_PRIVATE_TIMEOUT_S`, default 30 s). Only a full queue or an expired wait
/// fails the job with `busy`, which the hub turns into a retryable `503 busy` with `Retry-After`.
///
/// Holds no private data: only counters and the continuations of waiting jobs (memory only, nothing on disk or in
/// logs). Every job still resolves its id through `PrivateGallery`, which re-checks `isHidden` and the scope.
public actor PrivateJobQueue {
    public static let defaultMaxRunning = 4
    public static let defaultMaxWaiting = 32
    public static let defaultWaitTimeout: TimeInterval = 10

    public nonisolated let maxRunning: Int
    public nonisolated let maxWaiting: Int
    public nonisolated let waitTimeout: TimeInterval

    private struct Waiter {
        let id: UInt64
        let continuation: CheckedContinuation<Bool, Never>
        let timeout: Task<Void, Never>
    }

    private var running = 0
    private var waiters: [Waiter] = []
    private var nextID: UInt64 = 0

    public init(maxRunning: Int = PrivateJobQueue.defaultMaxRunning,
                maxWaiting: Int = PrivateJobQueue.defaultMaxWaiting,
                waitTimeout: TimeInterval = PrivateJobQueue.defaultWaitTimeout) {
        self.maxRunning = max(1, maxRunning)
        self.maxWaiting = max(0, maxWaiting)
        self.waitTimeout = max(0, waitTimeout)
    }

    /// Jobs currently holding a slot / waiting for one (tests and diagnostics).
    public var runningCount: Int { running }
    public var waitingCount: Int { waiters.count }

    /// Runs `body` once a slot is free. Throws `PrivateError.busy` without running it when the queue is full, the wait
    /// times out or the task is cancelled while waiting. The slot is released (handed to the next waiter) when `body`
    /// returns or throws.
    public nonisolated func run<T>(_ body: () async throws -> T) async throws -> T {
        try await acquire()
        do {
            let value = try await body()
            await release()
            return value
        } catch {
            await release()
            throw error
        }
    }

    private func acquire() async throws {
        if running < maxRunning, waiters.isEmpty { running += 1; return }
        guard waiters.count < maxWaiting, !Task.isCancelled else { throw PrivateError.busy }
        nextID &+= 1
        let id = nextID
        let wait = min(waitTimeout, 3600)   // finite and bounded, so the nanosecond conversion cannot trap
        let granted = await withTaskCancellationHandler {
            await withCheckedContinuation { (c: CheckedContinuation<Bool, Never>) in
                let timeout = Task { [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(max(0, wait) * 1_000_000_000))
                    guard !Task.isCancelled else { return }
                    await self?.abandon(id)
                }
                waiters.append(Waiter(id: id, continuation: c, timeout: timeout))
            }
        } onCancel: {
            Task { [weak self] in await self?.abandon(id) }
        }
        // A granted slot was handed over by release() with `running` unchanged.
        guard granted else { throw PrivateError.busy }
        // Cancelled, but the slot arrived before the cancellation did: pass it on instead of doing the work.
        if Task.isCancelled { release(); throw PrivateError.busy }
    }

    /// Hands the slot to the oldest waiter, or frees it.
    private func release() {
        assert(running > 0, "release without a slot")
        if waiters.isEmpty {
            running = max(0, running - 1)
            return
        }
        let next = waiters.removeFirst()
        next.timeout.cancel()
        next.continuation.resume(returning: true)
    }

    /// A waiter timed out or was cancelled: it leaves the queue without a slot. No-op if it was already granted.
    private func abandon(_ id: UInt64) {
        guard let i = waiters.firstIndex(where: { $0.id == id }) else { return }
        let w = waiters.remove(at: i)
        w.timeout.cancel()
        w.continuation.resume(returning: false)
    }
}
