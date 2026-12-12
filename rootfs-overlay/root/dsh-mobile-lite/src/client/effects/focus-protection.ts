export interface FocusProtectionStatus {
  state: 'checking' | 'active' | 'disabled' | 'failed' | 'unknown'
  enabled: boolean | null
  message: string
  retryEnabled?: boolean
  error?: boolean
}

// Read-only on mount; the POST exists only in the user's switch handler.
export async function requestFocusProtection(enabled?: boolean, signal?: AbortSignal): Promise<FocusProtectionStatus> {
  const action = enabled !== undefined
  const endpoint = new URL(`plugins/dsh-mobile-lite/command-menu-focus${action ? '' : '-status'}`, document.baseURI)
  const response = await fetch(endpoint, {
    method: action ? 'POST' : 'GET', cache: 'no-store', credentials: 'same-origin', signal,
    ...(action ? {
      headers: { 'content-type': 'application/json', 'x-dsh-mobile-lite-action': 'focus-protection' },
      body: JSON.stringify({ enabled }),
    } : {}),
  })
  const value = await response.json()
  if (!['active', 'disabled', 'failed'].includes(value.state)
    || !(typeof value.enabled === 'boolean' || value.enabled === null)
    || typeof value.message !== 'string'
    || (value.state === 'active' && value.enabled !== true)
    || (value.state === 'disabled' && value.enabled !== false)) {
    throw new Error(typeof value.message === 'string' ? value.message : '宿主返回了无效状态。')
  }
  return { ...value, error: !response.ok } as FocusProtectionStatus
}
