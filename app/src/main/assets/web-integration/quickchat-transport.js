// Install before DSH creates the Gateway. Only the top-level QuickChat page owns this hook.
(() => {
  if (window !== window.top || window.__DSH_TRANSPORT__ !== undefined) return
  const sockets = new Set()
  window.__DSH_TRANSPORT__ = {
    createWebSocket(url) {
      if (!new URL(url).pathname.endsWith('/api/remote.mux')) return new WebSocket(url)
      if (window.__dshaQuickChatBackground === true) {
        throw new Error('QuickChat is in the background')
      }
      const socket = new WebSocket(url)
      sockets.add(socket)
      socket.addEventListener('close', () => sockets.delete(socket), { once: true })
      return socket
    },
  }

  // Aborting the $events stream alone leaves the other streams on this socket alive.
  window.addEventListener('dsha:background', () => {
    for (const socket of sockets) {
      if (socket.readyState < 2) socket.close(1000, 'QuickChat background')
    }
  })
})()
