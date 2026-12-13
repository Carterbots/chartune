#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>

namespace ctune {

/* Single-producer / single-consumer lock-free ring buffer. This is the
 * only channel between the main thread (environment / peer updates)
 * and the real-time audio thread: the callback never allocates, locks,
 * or performs I/O. Capacity must be a power of two. When full, the
 * producer drops the newest item; environment state is periodic, so
 * the next push supersedes a dropped one. */
template <typename T, size_t Capacity>
class SpscRingBuffer {
    static_assert((Capacity & (Capacity - 1)) == 0,
                  "Capacity must be a power of two");

public:
    bool push(const T& item) {
        const uint32_t head = head_.load(std::memory_order_relaxed);
        const uint32_t next = head + 1;
        if (next - tail_.load(std::memory_order_acquire) > Capacity) {
            return false;
        }
        buffer_[head & (Capacity - 1)] = item;
        head_.store(next, std::memory_order_release);
        return true;
    }

    bool pop(T& out) {
        const uint32_t tail = tail_.load(std::memory_order_relaxed);
        if (tail == head_.load(std::memory_order_acquire)) return false;
        out = buffer_[tail & (Capacity - 1)];
        tail_.store(tail + 1, std::memory_order_release);
        return true;
    }

private:
    T buffer_[Capacity];
    std::atomic<uint32_t> head_{0};
    std::atomic<uint32_t> tail_{0};
};

} // namespace ctune
