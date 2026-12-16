export class ApiError extends Error {
  constructor(public readonly status: number, message: string) { super(message); }
}

export async function api<T>(path: string, token?: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers);
  if (token) headers.set("Authorization", `Bearer ${token}`);
  if (init?.body && !(init.body instanceof FormData)) headers.set("Content-Type", "application/json");
  const response = await fetch(`/api${path}`, { ...init, headers });
  if (!response.ok) {
    const problem = response.headers.get("content-type")?.includes("application/problem+json")
      ? await response.json().catch(() => undefined) : undefined;
    throw new ApiError(response.status,response.status === 401 ? "Sign-in required. Check your credentials." :
      problem?.detail || (response.status === 413 ? "The attachment is too large." : `Request failed (${response.status})`));
  }
  const body = await response.text();
  return (body ? JSON.parse(body) : undefined) as T;
}


export async function downloadFile(path: string, token: string, filename: string): Promise<void> {
  const response = await fetch(`/api${path}`, {headers:{Authorization:`Bearer ${token}`},cache:"no-store"});
  if (!response.ok) throw new Error(response.status === 401 ? "Sign-in required." : `Download failed (${response.status})`);
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  document.body.append(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}
