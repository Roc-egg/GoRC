// “强制中继”时对方的候选能不能用（docs/02 §5.2、docs/03 §11）。
//
// libdatachannel 的 relay 策略只是不把本机的其他候选告诉对方，libjuice 照样会从本机套接字直接向对方的每个候选发连通性检查，
// 对方收到就知道了我们的地址。所以对方的候选要先过这一关：只用与我们同一台中继服务器上的中继候选。直接发往那里的检查
// 会被中继丢掉（对方没有、也不知道要为我们的地址开权限），真正通的只有“我们的中继 ↔ 对方的中继”。
// 只看候选自称的类型不够：对方可以把自己的地址说成中继。
#pragma once

#include <algorithm>
#include <optional>
#include <string>
#include <vector>

namespace gorc::transport {

class RelayOnly {
public:
    enum class Verdict {
        ACCEPT,
        DROP,
        /** 还没拿到自己的中继地址，拿到后再问一次。 */
        WAIT,
    };

    /** 本机在中继服务器上分到了一个地址。 */
    void addOwn(const std::string &address) {
        if (std::find(own_.begin(), own_.end(), address) == own_.end()) own_.push_back(address);
    }

    /** relayed：候选自称是中继；address：数字形式的 IP，是域名（要解析才知道）时为空。 */
    Verdict check(bool relayed, const std::optional<std::string> &address) const {
        if (!relayed || !address) return Verdict::DROP;
        if (own_.empty()) return Verdict::WAIT;
        return std::find(own_.begin(), own_.end(), *address) != own_.end() ? Verdict::ACCEPT : Verdict::DROP;
    }

private:
    std::vector<std::string> own_;
};

}  // namespace gorc::transport
