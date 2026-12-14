export async function api<T>(path: string, token?: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers);
  if (token) headers.set("Authorization", `Bearer ${token}`);
  if (init?.body) headers.set("Content-Type", "application/json");
  const response = await fetch(`/api${path}`, { ...init, headers });
  if (!response.ok) {
    throw new Error(response.status === 401 ? "Sign-in required. Check your credentials." : `Request failed (${response.status})`);
  }
  const body = await response.text();
  return (body ? JSON.parse(body) : undefined) as T;
}
