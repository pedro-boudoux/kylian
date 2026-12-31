#include "parakeet_loader.h"

#include "ggml-backend.h"

#include <algorithm>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <functional>
#include <mutex>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {

constexpr int kWorkers = 4;

/** Smaller pieces are the names and shapes of tensors, which the library looks at right after it has read them. */
constexpr size_t kLarge = 64 * 1024;

/** The model file, for the library to read from, and the work that is still to be done for what it has read. */
class Loading {
public:
    Loading(const char * data, size_t size) : data_(data), size_(size) {
        for (int i = 0; i < kWorkers; ++i) {
            workers_.emplace_back([this] { work(); });
        }
    }

    ~Loading() {
        finish();
    }

    size_t read(void * output, size_t wanted) {
        flush();
        const size_t count = std::min(wanted, size_ - at_);
        ended_ = count < wanted;
        const char * source = data_ + at_;
        at_ += count;
        if (count < kLarge) {
            memcpy(output, source, count);
        } else {
            // The library may only want to pass this on to a tensor. See arrange().
            output_ = output;
            source_ = source;
            count_ = count;
        }
        return count;
    }

    /** Whether [data] is what was read last, and is now on its way into [tensor]. */
    bool arrange(ggml_tensor * tensor, const void * data, size_t offset, size_t size);

    bool ended() {
        flush();
        return ended_;
    }

    /** Waits until every tensor is complete. */
    void finish() {
        flush();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            closed_ = true;
        }
        changed_.notify_all();
        for (auto & worker : workers_) {
            worker.join();
        }
        workers_.clear();
    }

private:
    void flush() {
        if (output_ != nullptr) {
            add([output = output_, source = source_, count = count_] { memcpy(output, source, count); });
            output_ = nullptr;
        }
    }

    void add(std::function<void()> job) {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            jobs_.push_back(std::move(job));
        }
        changed_.notify_one();
    }

    void work() {
        std::unique_lock<std::mutex> lock(mutex_);
        while (true) {
            changed_.wait(lock, [this] { return closed_ || !jobs_.empty(); });
            if (jobs_.empty()) {
                return;
            }
            auto job = std::move(jobs_.front());
            jobs_.pop_front();
            lock.unlock();
            job();
            lock.lock();
        }
    }

    const char * data_;
    size_t size_;
    size_t at_ = 0;
    bool ended_ = false;

    // What was read last, if it is large and nobody has it yet.
    void * output_ = nullptr;
    const char * source_ = nullptr;
    size_t count_ = 0;

    std::mutex mutex_;
    std::condition_variable changed_;
    std::deque<std::function<void()>> jobs_;
    bool closed_ = false;
    std::vector<std::thread> workers_;
};

thread_local Loading * t_loading = nullptr;

} // namespace

extern "C" void __real_ggml_backend_tensor_set(ggml_tensor * tensor, const void * data, size_t offset, size_t size);

bool Loading::arrange(ggml_tensor * tensor, const void * data, size_t offset, size_t size) {
    if (output_ == nullptr || data != output_ || size != count_) {
        return false;
    }
    add([=, source = source_] { __real_ggml_backend_tensor_set(tensor, source, offset, size); });
    output_ = nullptr;
    return true;
}

// The library fills one tensor after the other with this.
extern "C" void __wrap_ggml_backend_tensor_set(ggml_tensor * tensor, const void * data, size_t offset, size_t size) {
    if (t_loading == nullptr || !t_loading->arrange(tensor, data, offset, size)) {
        __real_ggml_backend_tensor_set(tensor, data, offset, size);
    }
}

parakeet_context * load_parakeet(const std::string & path, parakeet_context_params params) {
    const int file = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (file < 0) {
        return nullptr;
    }
    struct stat info {};
    void * data = MAP_FAILED;
    if (fstat(file, &info) == 0 && info.st_size > 0) {
        data = mmap(nullptr, static_cast<size_t>(info.st_size), PROT_READ, MAP_PRIVATE, file, 0);
    }
    close(file);
    if (data == MAP_FAILED) {
        return nullptr;
    }

    const auto size = static_cast<size_t>(info.st_size);
    parakeet_context * ctx = nullptr;
    {
        Loading loading(static_cast<const char *>(data), size);
        parakeet_model_loader loader = {
            /*.context =*/ &loading,
            /*.read    =*/ [](void * from, void * output, size_t wanted) { return static_cast<Loading *>(from)->read(output, wanted); },
            /*.eof     =*/ [](void * from) { return static_cast<Loading *>(from)->ended(); },
            // Called before the library uses the weights, and also before it frees them after a failure.
            /*.close   =*/ [](void * from) { static_cast<Loading *>(from)->finish(); },
        };
        t_loading = &loading;
        ctx = parakeet_init_with_params(&loader, params);
        t_loading = nullptr;
    }
    munmap(data, size);
    return ctx;
}
