export interface Conversation { id:string; title:string; status:string; activeTaskId?:string|null; updatedAt?:string; lastSeq?:number; runLeaseExpired?:boolean }
export interface ConversationCursor { updatedAt:string; id:string }
export interface Allocation { requirementId:string; quantity:number }
export interface PlanItem { productId:number; name:string; quantity:number; unitPrice:string; lineAmount:string; imageUrl?:string|null; attributes:Record<string,unknown>; requirementAllocations:Allocation[] }
export interface Requirement { requirementId:string; categoryId:number; productType:string; quantity:number; constraints:Array<{attribute:string;operator:string;value:unknown}>; preferences:Array<{attribute:string;operator:string;value:unknown}> }
export interface Evidence { strategy?:string; releaseFacts?:Array<{productId:number;releaseDate:string;sourceRef:string;sourceKind:string;reviewStale:boolean}>; dataKind?:string; windowStart?:string; windowEnd?:string; asOf?:string; items?:Array<{productId:number;units30d:number}>; reported?:{truncated?:boolean;stopReason?:string} }
export interface PlanOption { id:string; slotNo:number; revision:number; strategy:string; planId:string; status:string; totalAmount:string; items:PlanItem[]; evidence:Evidence; canSelect:boolean; selected:boolean; exclusionLimitReached:boolean; invalidationCode?:string|null }
export interface OptionsView { taskId:string; conversationId:string; taskVersion:number; requirementsVersion:number; selectionVersion:number; group:{id:string;status:string;options:PlanOption[]}|null; selection:{optionId:string;optionRevision:number;planId:string;selectionVersion:number;activeConfirmation:{id:string;status:string;expiresAt:string}|null}|null; task:{status:string;budget:string|null;requirements:{items:Requirement[];ranking:string};orderSummary?:OrderSummary|null}; dataLimitations?:string[] }
export interface DisplayCard { type:string; taskId?:string; planId?:string; confirmationId?:string; title?:string; description?:string; totalAmount?:string; status?:string }
export interface ProcurementMessage { id:string;seq:number;role:string;text:string;requestId?:string;generationState?:string|null;cardPayload?:{cards?:DisplayCard[]}|null }
export interface ProcurementContext { conversation:Conversation;messages:ProcurementMessage[];task?:OptionsView }
export interface MessagePage { items:ProcurementMessage[];nextBeforeSeq:number|null }
export interface OrderSummary { orderId:number;orderNo:string;totalAmount:string;status:number;paymentStatus:number }
export interface PurchaseConfirmation { id:string;conversationId:string;taskId:string;planId:string;optionId:string;optionRevision:number;requirementsVersion:number;selectionVersion:number;status:string;expiresAt:string;items:PlanItem[];totalAmount:string;shippingSummary:{name:string;phone:string;address:string};paymentMethod:string;remark:string|null }
export interface ConfirmationResult { confirmation:PurchaseConfirmation;orderSummary:OrderSummary|null;expired:boolean;errorCode:string|null;message:string }
export interface DecisionResult { status:string;orderSummary:OrderSummary|null;errorCode:string|null;message:string }
export interface ProcurementCommand { operation:string;arguments:Record<string,unknown> }
export interface TurnResult { replayed:boolean;runId:string;answer?:string;message?:ProcurementMessage;data?:unknown[];confirmation?:PurchaseConfirmation|null }
export interface AddressChoice { id:number;label:string;isDefault:boolean }
