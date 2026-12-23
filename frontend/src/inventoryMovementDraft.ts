export type MovementDraft = {
  operationId:string;kind:string;itemId:number;locationId:number;destinationId:number|null;
  quantity:string;unitCost:string|null;reason:string;
};

// A pending movement is only a local retry record; it is not assumed to be
// committed. Scope by both organization and account and persist per tab.
const drafts=new Map<string,MovementDraft|null>();
const key=(scope:string)=>"fleettrack:stock-movement:"+scope;

export function pendingMovement(scope:string):MovementDraft|undefined {
  if (drafts.has(scope)) return drafts.get(scope)??undefined;
  try {
    const value=JSON.parse(sessionStorage.getItem(key(scope))??"null");
    if (typeof value?.operationId==="string" && typeof value.kind==="string" &&
        typeof value.itemId==="number" && typeof value.locationId==="number" &&
        (value.destinationId===null || typeof value.destinationId==="number") &&
        typeof value.quantity==="string" && (value.unitCost===null || typeof value.unitCost==="string") &&
        typeof value.reason==="string") return value as MovementDraft;
  } catch { /* Session storage may not be available. */ }
}

export function rememberMovement(scope:string,draft:MovementDraft|null) {
  drafts.set(scope,draft);
  try {
    if (draft) sessionStorage.setItem(key(scope),JSON.stringify(draft));
    else sessionStorage.removeItem(key(scope));
  } catch { /* Keep the retry record in memory while this page is open. */ }
}
