import { useState, type FormEvent } from "react";
import { api } from "./api";
import { Icon } from "./Icon";
import { ThemeToggle } from "./Theme";
import type { Session } from "./session";

export function Login({ onLogin, phone, notice }: {onLogin: (session: Session) => void; phone: boolean; notice?: string}) {
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError("");
    try {
      const { token, role, organizationId, accountId } = await api<Omit<Session, "email">>("/login", undefined,
        { method: "POST", body: JSON.stringify({ email, password }) });
      if (role === "DRIVER" && (!organizationId || !/^[1-9][0-9]*$/.test(accountId))) {
        throw new Error("FleetTrack is updating. Reload this page and try again.");
      }
      onLogin({ email, token, role, organizationId, accountId });
    } catch (error) {
      setError((error as Error).message);
    } finally { setBusy(false); }
  }
  return <main className="phone-page"><form className="phone-card" onSubmit={submit}>
    <header className="phone-header"><span className="brand-mark"><Icon name="truck" /></span><strong>FleetTrack</strong>
      <div className="header-actions"><ThemeToggle /></div></header>
    <h1>{phone ? "Driver GPS" : "Fleet operations"}</h1>
    <p>{phone ? "Use your driver account to share your GPS." : "Use your fleet account to monitor vehicles."}</p>
    <label>Email<input type="email" autoComplete="username" required value={email} onChange={e => setEmail(e.target.value)} /></label>
    <label>Password<input type="password" autoComplete="current-password" required value={password} onChange={e => setPassword(e.target.value)} /></label>
    {notice && <p role="status">{notice}</p>}
    {error && <p className="error" role="alert">{error}</p>}
    <button className="primary" disabled={busy}>{busy ? "Signing in…" : "Sign in"}</button>
  </form></main>;
}
