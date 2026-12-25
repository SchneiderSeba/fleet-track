// Keep the exact pending PUT per vehicle/account/tab across navigation and reload.
export type ProfileDraft = {suffix:string; description:string; body:Record<string,unknown>};
const drafts=new Map<string,ProfileDraft|null>();
const key=(scope:string)=>"fleettrack:vehicle-profile-write:"+scope;
const uuid="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
const valid=new RegExp("^/(technical|(?:odometer|parts|maintenance)/"+uuid+"|maintenance/"+uuid+"/complete/"+uuid+")$");
export function pendingProfile(scope:string):ProfileDraft|undefined {
  if(drafts.has(scope)) return drafts.get(scope)??undefined;
  try {
    const value=JSON.parse(sessionStorage.getItem(key(scope))??"null");
    if(typeof value?.suffix==="string"&&valid.test(value.suffix)&&typeof value.description==="string"&&
      value.body&&typeof value.body==="object"&&!Array.isArray(value.body)) return value as ProfileDraft;
  } catch { /* Retain in-memory state when storage is disabled. */ }
}
export function rememberProfile(scope:string,draft:ProfileDraft|null) {
  drafts.set(scope,draft);
  try { if(draft) sessionStorage.setItem(key(scope),JSON.stringify(draft)); else sessionStorage.removeItem(key(scope)); }
  catch { /* The same-tab request still remains in memory. */ }
}
