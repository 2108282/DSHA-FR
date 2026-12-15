import type { ClientContext } from '@deepseek-ai/dsh-client-runtime/client'
import { installMobileBackDispatcher } from './effects/mobile-back-dispatcher.ts'

/** 声明 Cordis 客户端服务依赖（侧边栏开关需要调用 ctx.layout.toggleSidebar） */
export const inject = ['layout']

/**
 * 移动端全面屏手势与侧滑返回分发中枢入口：
 * 挂载 triggerMobileBack 全局调度函数（无门控直绑 window，WebView 可随时调用）
 */
export function apply(ctx: ClientContext): void {
  installMobileBackDispatcher(ctx)

  // 连接服务缺失时仍保留手势分发；由旧版网页自己的连接循环恢复。
  ctx.inject(['connection'], (scope) => {
    const connection = scope.get('connection') as {
      readonly isLoopback: boolean
      state: { getSnapshot(): string | undefined; subscribe(listener: () => void): () => void }
      reconnect(): void
    }
    scope.effect(() => {
      if (typeof window === 'undefined') return
      const page = window as Window & { __dshaQuickChatBackground?: boolean }
      // 飞行模式或未连接外网时，本机 127.0.0.1 仍可访问。
      const canResume = () => connection.isLoopback || window.navigator?.onLine !== false
      // APK 负责关闭本页的 remote.mux。这里暂停 Connection 自己的重试循环。
      let resumeWatch: (() => void) | undefined
      const onBackground = (): void => {
        if (resumeWatch) return
        // Gateway 可能在插件之后才启动监听，真实网络切换也可能重新触发 connecting。
        // 等状态发布结束再同步，避免在 Connection 的回调中重入。
        resumeWatch = connection.state.subscribe(() => {
          if (connection.state.getSnapshot() === 'disconnected') return
          queueMicrotask(() => {
            if (resumeWatch && connection.state.getSnapshot() !== 'disconnected') {
              window.dispatchEvent(new Event('offline'))
            }
          })
        })
        window.dispatchEvent(new Event('offline'))
      }
      const onForeground = (): void => {
        if (page.__dshaQuickChatBackground === true) return
        if (resumeWatch) {
          resumeWatch()
          resumeWatch = undefined
          if (!canResume()) return
          window.dispatchEvent(new Event('online'))
          // 跳过首次重试退避，不重载页面或重新登录。
          connection.reconnect()
          return
        }
        // connecting 包含正在握手和退避重试；不要打断已有连接或重试。
        if (canResume() && connection.state.getSnapshot() === 'disconnected') {
          connection.reconnect()
        }
      }
      window.addEventListener('dsha:background', onBackground)
      window.addEventListener('dsha:foreground', onForeground)
      if (page.__dshaQuickChatBackground === true) onBackground()
      return () => {
        window.removeEventListener('dsha:background', onBackground)
        window.removeEventListener('dsha:foreground', onForeground)
        if (resumeWatch) {
          resumeWatch()
          resumeWatch = undefined
          if (canResume()) window.dispatchEvent(new Event('online'))
        }
      }
    }, 'dsh-quickchat-gesture: QuickChat background connection lifecycle')
  })
}

export { triggerMobileBack, installMobileBackDispatcher } from './effects/mobile-back-dispatcher.ts'
