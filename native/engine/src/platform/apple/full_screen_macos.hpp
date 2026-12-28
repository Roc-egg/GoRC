// macOS 全屏时收起系统的菜单栏与标题栏（docs/01 §8.2）。
#pragma once

namespace gorc::platform::apple {

/**
 * 窗口全屏时，鼠标碰到屏幕上边，系统会滑下菜单栏和标题栏，盖住会话工具栏与对方画面的最上边。
 * [hidden] 为 true 时不再滑出，为 false 时恢复；窗口不在全屏时先记下，进入全屏后生效。任何线程都可以调用，不阻塞。
 */
void hideMenuBarInFullScreen(bool hidden);

/**
 * 窗口是不是已经完全进入全屏（切换的动画也结束了）。调用过 hideMenuBarInFullScreen 之后才知道。任何线程都可以调用。
 */
bool fullScreenSettled();

/**
 * 让 [window] 的上边始终贴着 [owner] 的上边（都是 NSWindow *，已经关掉的不理会）。系统会把显示着的窗口都挪到菜单栏
 * 下面，全屏时菜单栏收起了也照挪，不这样做，悬浮的工具栏上面会空出一条菜单栏的高度。任何线程都可以调用，不阻塞。
 */
void stickToTopOf(void *window, void *owner);

}  // namespace gorc::platform::apple
