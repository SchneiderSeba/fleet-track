import {api, ApiError} from "./api";

export type PurchaseStatus="all"|"pending"|"received";
export type PurchaseFilters={status:PurchaseStatus;supplier:string;from:string;to:string;search:string};
export type Order={id:number;supplier:string;item:string;unit:string;location:string;
  ordered:number;received:number;unitCost:number;expectedDate:string};
export type OrderPage={items:Order[];nextBeforeId:string|null;totalCount:number;pendingCount:number;receivedCount:number};
export const initialPurchaseFilters:PurchaseFilters={status:"pending",supplier:"",from:"",to:"",search:""};

export function fetchPurchasePage(token:string,filters:PurchaseFilters,cursor?:string,signal?:AbortSignal) {
  const params=new URLSearchParams({status:filters.status,limit:"25"});
  if (filters.supplier) params.set("supplierId",filters.supplier);
  if (filters.from) params.set("from",filters.from);
  if (filters.to) params.set("to",filters.to);
  if (filters.search.trim()) params.set("search",filters.search.trim());
  if (cursor) params.set("beforeId",cursor);
  return api<OrderPage>(`/admin/purchasing/orders/page?${params}`,token,{signal});
}

// Retry a delivery independently of the visible page and current order status.
// A confirmation can be lost after the order became Fully received.
export type ReceiptDraft={orderId:number;operationId:string;quantity:string};
const drafts=new Map<string,ReceiptDraft|null>();
const key=(scope:string)=>"fleettrack:purchase-retry:"+scope;
const legacyKey=(id:number)=>"fleettrack:purchase-receipt:"+id;
function validReceipt(value:unknown):value is Pick<ReceiptDraft,"operationId"|"quantity"> {
  if (!value || typeof value!=="object") return false;
  const v=value as Partial<ReceiptDraft>;
  return typeof v.operationId==="string" && typeof v.quantity==="string";
}
export function pendingPurchaseReceipt(scope:string):ReceiptDraft|undefined {
  if (drafts.has(scope)) return drafts.get(scope)??undefined;
  try {
    const value=JSON.parse(sessionStorage.getItem(key(scope))??"null");
    if (validReceipt(value) && typeof (value as ReceiptDraft).orderId==="number")
      return value as ReceiptDraft;
  } catch { /* Storage is optional; the in-memory draft still allows retry. */ }
}
export function legacyPurchaseReceipt(id:number):ReceiptDraft|undefined {
  // Previous releases saved per-order retry records. Offer them only on an
  // order returned by the authenticated server, never as a list of foreign IDs.
  try {
    const value=JSON.parse(sessionStorage.getItem(legacyKey(id))??"null");
    if (validReceipt(value)) return {orderId:id,operationId:value.operationId,quantity:value.quantity};
  } catch {}
}
export function rememberPurchaseReceipt(scope:string,draft:ReceiptDraft|null,clearedOrder?:number) {
  drafts.set(scope,draft);
  try {
    if (draft) sessionStorage.setItem(key(scope),JSON.stringify(draft));
    else sessionStorage.removeItem(key(scope));
    if (clearedOrder!==undefined) sessionStorage.removeItem(legacyKey(clearedOrder));
  } catch {}
}
const definitive=new Set([
  "Provide a request ID and a positive quantity (up to 3 decimal places).",
  "The delivery exceeds this order's outstanding quantity.",
  "The delivery cannot be added to this stock balance.",
  "The stock balance changed; retry the delivery.",
]);
export function receiptRejected(error:unknown) {
  return error instanceof ApiError && [400,409].includes(error.status) && definitive.has(error.message);
}
