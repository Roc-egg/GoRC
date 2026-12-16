#include "util/signals.hpp"

#include <mutex>

#if !defined(_WIN32)
#include <csignal>
#endif

namespace gorc::util {

void ignoreSigpipeIfDefault() {
#if !defined(_WIN32)
    static std::once_flag once;
    std::call_once(once, [] {
        struct sigaction current {};
        if (sigaction(SIGPIPE, nullptr, &current) != 0) return;
        const bool isDefault = (current.sa_flags & SA_SIGINFO) == 0 && current.sa_handler == SIG_DFL;
        if (isDefault) std::signal(SIGPIPE, SIG_IGN);
    });
#endif
}

}  // namespace gorc::util
