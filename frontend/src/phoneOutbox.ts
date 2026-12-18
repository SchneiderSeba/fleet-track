export type GpsFix = {
  recordedAt: string; latitude: number; longitude: number; accuracy: number;
  speed: number | null; heading: number | null; altitude: number | null;
};
export type Position = GpsFix & {eventId: string; sequence: number};
export type Signal = {eventId: string; recordedAt: string; status: "LOST" | "VALID"};
export type ShiftStop = {id: string; endedAt: string; gpsPermissionDenied?: true};

type Payload =
  | {kind: "position"; data: Position}
  | {kind: "signal"; data: Signal}
  | {kind: "stop"; data: ShiftStop};
export type Entry = Payload & {account: string; id: string; order: number; rejected?: 1};
type State = {account: string; browser: string; order: number; confirmed: number; gpsLost?: boolean;
  startRequest?: string; shift?: string; stop?: ShiftStop; pendingPermissionDenied?: true; lastCaptureAt?: string; lastLossAt?: string};
export type PhoneAccount = Readonly<{organizationId: string; accountId: string}>;
export type Snapshot = {browser: string; confirmed: number; pendingPositions: number; pendingSignals: number;
  rejected: number; shift?: string; startRequest?: string; stop?: ShiftStop; pendingPermissionDenied?: true};

const LIMIT = 10_000;
const accountKey = ({organizationId,accountId}: PhoneAccount) => {
  if (!organizationId || !/^[1-9][0-9]*$/.test(accountId)) throw new Error("Sign in again before using GPS.");
  return JSON.stringify(["owner-v2",organizationId,accountId]);
};
const isUuid = (value: unknown): value is string =>
  typeof value === "string" && /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value);

// Read only the old browser ID as a hint for the server registry. Old
// email-keyed readings and closures have no immutable owner and stay untouched.
export async function legacyBrowser(db: IDBDatabase,email: string,storage: Storage): Promise<string | undefined> {
  const key = email.trim().toLowerCase();
  const previous = await request(db.transaction("accounts").objectStore("accounts").get(key));
  if (isUuid(previous?.browser)) return previous.browser;
  try {
    const id = storage.getItem("fleettrack-phone:" + key + ":id");
    return isUuid(id) ? id : undefined;
  } catch { return undefined; }
}
const request = <T>(item: IDBRequest<T>) => new Promise<T>((resolve,reject) => {
  item.onsuccess = () => resolve(item.result);
  item.onerror = () => reject(item.error);
});

export function openPhoneDatabase(factory = indexedDB): Promise<IDBDatabase> {
  const opening = factory.open("fleettrack-phone-outbox",1);
  opening.onupgradeneeded = () => {
    const db = opening.result;
    db.createObjectStore("accounts",{keyPath:"account"});
    const outbox = db.createObjectStore("outbox",{keyPath:["account","id"]});
    outbox.createIndex("order",["account","order"]);
    outbox.createIndex("kind",["account","kind"]);
    outbox.createIndex("rejected",["account","rejected"]);
  };
  return request(opening);
}

export class PhoneOutbox {
  private account: string;
  constructor(private db: IDBDatabase, account: PhoneAccount, private uuid = () => crypto.randomUUID()) {
    this.account = accountKey(account);
  }

  private async tx<T>(mode: IDBTransactionMode, work: (state: IDBObjectStore, queue: IDBObjectStore) => Promise<T>) {
    const tx = this.db.transaction(["accounts","outbox"],mode, mode === "readwrite" ? {durability:"strict"} : undefined);
    const complete = new Promise<void>((resolve,reject) => {
      tx.oncomplete = () => resolve();
      tx.onabort = () => reject(tx.error ?? new Error("Local storage transaction aborted."));
    });
    try {
      const [value] = await Promise.all([work(tx.objectStore("accounts"),tx.objectStore("outbox")),complete]);
      return value;
    } catch (error) {
      try { tx.abort(); } catch { /* The transaction may have ended already. */ }
      throw error;
    }
  }

  async initialize() {
    return this.tx("readwrite",async accounts => {
      if (await request(accounts.get(this.account))) return;
      const state: State = {account:this.account,browser:this.uuid(),order:0,confirmed:0};
      accounts.put(state);
    });
  }

  private async state(accounts: IDBObjectStore): Promise<State> {
    const value = await request(accounts.get(this.account));
    if (!value) throw new Error("Phone storage is not ready.");
    return value;
  }

  private add(state: State, queue: IDBObjectStore, payload: Payload, id: string) {
    queue.add({account:this.account,id,order:++state.order,...payload} satisfies Entry);
  }

  async snapshot(): Promise<Snapshot> {
    return this.tx("readonly",async (accounts,queue) => {
      const [state,pendingPositions,pendingSignals,rejected] = await Promise.all([
        this.state(accounts),
        request(queue.index("kind").count([this.account,"position"])),
        request(queue.index("kind").count([this.account,"signal"])),
        request(queue.index("rejected").count([this.account,1]))
      ]);
      return {browser:state.browser,confirmed:state.confirmed,pendingPositions,pendingSignals,rejected,
        shift:state.shift,startRequest:state.startRequest,stop:state.stop,pendingPermissionDenied:state.pendingPermissionDenied};
    });
  }

  async startId() {
    return this.tx("readwrite",async accounts => {
      const state = await this.state(accounts);
      if (state.stop) throw new Error("Sync your pending shift closure before starting again.");
      if (state.shift) return state.shift;
      state.startRequest ??= this.uuid();
      accounts.put(state);
      return state.startRequest;
    });
  }

  async markStarted(requestId: string,id: string,ended: boolean) {
    return this.tx("readwrite",async accounts => {
      const state = await this.state(accounts);
      // A stale response must not reopen an already closed, or different, local shift.
      if ((state.startRequest ?? state.shift) !== requestId || state.stop) return false;
      state.startRequest = undefined;
      if (state.shift !== id || ended) state.pendingPermissionDenied = undefined;
      state.shift = ended ? undefined : id;
      accounts.put(state);
      return !ended;
    });
  }

  async enqueuePosition(fix: GpsFix): Promise<Position | null | undefined> {
    return this.tx("readwrite",async (accounts,queue) => {
      const state = await this.state(accounts);
      if (!state.shift || state.stop) return;
      if (state.lastCaptureAt === fix.recordedAt || (state.lastLossAt && fix.recordedAt <= state.lastLossAt)) return null;
      if (await request(queue.index("kind").count([this.account,"position"])) >= LIMIT) {
        throw new Error("The GPS queue is full. Reconnect before resuming.");
      }
      if (state.gpsLost !== false) {
        const eventId = this.uuid();
        this.add(state,queue,{kind:"signal",data:{eventId,recordedAt:fix.recordedAt,status:"VALID"}},eventId);
        state.gpsLost = false;
        state.lastLossAt = undefined;
      }
      const eventId = this.uuid();
      const position = {...fix,eventId,sequence:state.order+1};
      this.add(state,queue,{kind:"position",data:position},eventId);
      state.lastCaptureAt = fix.recordedAt;
      accounts.put(state);
      return position;
    });
  }

  async recordLoss(recordedAt: string) {
    return this.tx("readwrite",async (accounts,queue) => {
      const state = await this.state(accounts);
      if (!state.shift || state.stop || state.gpsLost) return;
      state.gpsLost = true;
      state.lastLossAt = recordedAt;
      const eventId = this.uuid();
      this.add(state,queue,{kind:"signal",data:{eventId,recordedAt,status:"LOST"}},eventId);
      accounts.put(state);
    });
  }

  async recordPermissionDenied() {
    return this.tx("readwrite",async accounts => {
      const state = await this.state(accounts);
      if (!state.shift || state.stop) return;
      state.pendingPermissionDenied = true;
      accounts.put(state);
    });
  }

  async acknowledgePermissionDenied(shift: string) {
    return this.tx("readwrite",async accounts => {
      const state = await this.state(accounts);
      if (state.shift !== shift || state.stop) return;
      state.pendingPermissionDenied = undefined;
      accounts.put(state);
    });
  }

  async enqueueStop(endedAt: string) {
    return this.tx("readwrite",async (accounts,queue) => {
      const state = await this.state(accounts);
      if (!state.shift || state.stop) return state.stop;
      state.stop = {id:state.shift,endedAt,
        ...(state.pendingPermissionDenied ? {gpsPermissionDenied: true} : {})};
      this.add(state,queue,{kind:"stop",data:state.stop},"stop:" + state.shift);
      accounts.put(state);
      return state.stop;
    });
  }

  async batch(limit = 12): Promise<Entry[]> {
    return this.tx("readonly",async (_accounts,queue) => {
      const pending: Entry[] = [];
      const range = IDBKeyRange.bound([this.account,0],[this.account,Number.MAX_SAFE_INTEGER]);
      await new Promise<void>((resolve,reject) => {
        const lookup = queue.index("order").openCursor(range);
        lookup.onerror = () => reject(lookup.error);
        lookup.onsuccess = () => {
          const cursor = lookup.result;
          if (!cursor || pending.length === limit) return resolve();
          const item = cursor.value as Entry;
          if (item.kind !== "stop" && !item.rejected) pending.push(item);
          cursor.continue();
        };
      });
      return pending;
    });
  }

  async acknowledge(id: string) {
    return this.tx("readwrite",async (accounts,queue) => {
      const key = [this.account,id];
      const entry = await request(queue.get(key)) as Entry | undefined;
      if (!entry) return false;
      const state = await this.state(accounts);
      if (entry.kind === "position") state.confirmed++;
      if (entry.kind === "stop" && state.stop?.id === entry.data.id) {
        state.stop = undefined;
        state.shift = undefined;
        state.pendingPermissionDenied = undefined;
        state.gpsLost = undefined;
        state.lastCaptureAt = undefined;
        state.lastLossAt = undefined;
      }
      queue.delete(key);
      accounts.put(state);
      return true;
    });
  }

  async rejectEntry(id: string) {
    return this.tx("readwrite",async (_accounts,queue) => {
      const entry = await request(queue.get([this.account,id])) as Entry | undefined;
      if (entry) queue.put({...entry,rejected:1});
    });
  }
}
