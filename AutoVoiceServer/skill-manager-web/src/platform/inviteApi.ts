export async function request<T>(path: string, data?: object, signal?: AbortSignal): Promise<T> {
  const response = await fetch('/api/admin/invite/' + path, {
    method: data ? 'POST' : 'GET', credentials: 'same-origin', redirect: 'error', cache: 'no-store', signal,
    headers: data ? { 'Content-Type': 'application/json', 'X-Invite-CSRF': '1' } : {},
    body: JSON.stringify(data),
  })
  if (!response.ok) throw response.status
  return response.json()
}
