// macOS 控制对方时，按键不经过本机的输入法（docs/01 §8.2）。
#pragma once

namespace gorc::platform::apple {

/**
 * [bypassed] 为 true 时，本应用窗口里的按键不再交给系统输入法，为 false 时恢复。远程画面取得键盘焦点时打开：按键原样
 * 发给对方，由对方的输入法处理，本机的输入法不该弹出候选条。任何线程都可以调用，不阻塞。
 */
void bypassInputMethod(bool bypassed);

}  // namespace gorc::platform::apple
