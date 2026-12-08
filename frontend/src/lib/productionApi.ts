import {requestApi, type ApiResult} from './api';

/** 生产记录接口客户端（S2-R01–R19）。数量为三位小数字符串，金额两位。 */

export function newRequestId(): string {
  return crypto.randomUUID();
}

export const RECORD_TYPES = ['EXECUTION', 'PLATE_INPUT', 'ROD_HANDOVER', 'ROD_OUTPUT', 'WIRE_OUTPUT', 'NO_OUTPUT'] as const;
export type RecordType = (typeof RECORD_TYPES)[number];

export const RECORD_TYPE_LABELS: Record<RecordType, string> = {
  EXECUTION: '开工停工记录', PLATE_INPUT: '铜板投料', ROD_HANDOVER: '接收铜杆',
  ROD_OUTPUT: '铜杆称重', WIRE_OUTPUT: '铜丝称重', NO_OUTPUT: '零产出确认',
};

export const EXECUTION_STATE_LABELS: Record<string, string> = {
  NOT_STARTED: '未开始', IN_PROGRESS: '进行中', STOPPED: '已停止', COMPLETED: '已结束',
};

export const WEIGHING_STATE_LABELS: Record<string, string> = {
  PENDING: '待统计', RECORDED: '已有称重', CONFIRMED_ZERO: '明确零产出',
};

export interface TaskSummary {
  taskId: string; workshopId: string; materialId: string;
  /** 产品名称与规格：列表直接来自物料表，不再依赖前端硬编码。 */
  materialName?: string | null; materialSpec?: string | null;
  /** 任务来源：PLANNED 计划内，UNPLANNED 计划外独立任务。 */
  origin?: string;
  plannedDate: string; sequenceNo: number; orderIds: string[]; orderNos?: string[]; version: number;
  plannedQualifiedTon: string | null; actualQualifiedTon: string | null; varianceTon: string | null;
  /** 完成进度百分比（实际合格量 / 计划合格量），未称重时为 null。 */
  completedPercent: string | null;
  /** 待核对产量：已登记但未确认，不计入完成进度。 */
  pendingQualifiedTon?: string | null;
  hasPendingReview?: boolean;
  /** 待核对记录落在哪些日期（同一任务可跨天继续称重）。 */
  pendingDates?: string[];
  executionState: string; weighingState: string;
}

export interface TaskDetail extends TaskSummary {
  planId: string; plannedPlateTon: string | null; plannedRodUseTon: string | null;
  materialName: string | null; materialSpec: string | null;
  orders: {orderId: string; orderNo: string; customerName: string; quantityKind: string;
    quantityTon: string | null; version: number; productionResult: string}[];
  plateInputSummaryTon: string | null; plateInputCount: number;
  executions: {recordId: string; actualDate: string; startedAt: string | null;
    stoppedAt: string | null; operatorName: string; version: number}[];
  handoverCount: number;
  reservations: {reservationId: string; materialId: string; reservedTon: string | null;
    remainingTon: string | null}[];
  inventory: {materialId: string; physicalTon: string | null; version: number} | null;
  missingItems: string[]; availableActions: string[];
}

export interface TimelineItem {
  recordType: RecordType; recordId: string; actualDate: string; recordedAt: string | null;
  workshopId: string | null; materialId: string | null; taskId: string | null;
  operatorName: string; source: string;
  productionGroupId?: string; groupVersion?: number; anchorActualDate?: string;
  quantityTon?: string | null; rejectedQuantityTon?: string | null;
  sentQuantityTon?: string | null; receivedQuantityTon?: string | null;
  orderId?: string | null; voidedAt?: string | null;
  startedAt?: string | null; stoppedAt?: string | null;
  /** 投入量快照与核对状态：待核对的产量不计入库存与完成进度。 */
  inputQuantityTon?: string | null;
  reviewState?: 'PENDING' | 'CONFIRMED' | 'VOID' | null;
  pendingReview?: boolean;
  expectedRejectedQuantityTon?: string | null;
  /** 所属任务已登记结束：这条记录只读。 */
  taskCompleted?: boolean;
}

export interface RecordDetailPayload {
  recordType: string; recordId: string; original: Record<string, unknown> | null;
  current: Record<string, unknown> | null; version: number;
  corrections: {changeLogId: string; action: string; reason: string | null;
    operatorName: string; recordedAt: string | null}[];
  movement: {movementId: string; materialId?: string; movementType: string; quantityDeltaTon: string;
    physicalAfterTon: string; businessDate: string} | null;
  /** 不合格品回库流水：说明不合格品进了哪个原料、进了多少。 */
  rejectedMovement?: {movementId: string; materialId?: string; movementType: string;
    quantityDeltaTon: string; physicalAfterTon: string; businessDate: string} | null;
  missingItems: string[];
  handoverState?: string; errorRate?: string | null;
  taskShares?: {taskId: string; quantityTon: string}[];
  allocations?: {allocationId: string; orderId: string; orderNo: string;
    quantityTon: string; releasedTon: string}[];
  /** 核对状态：待核对的记录还没入库。 */
  reviewState?: 'PENDING' | 'CONFIRMED' | 'VOID' | null;
  reviewedBy?: string | null;
  reviewedAt?: string | null;
}

export interface DayStatus {
  workshopId: string; actualDate: string; version: number; sourceRevision: number;
  confirmedSourceRevision: number | null; recordsComplete: boolean;
  confirmedBy: string | null; confirmedAt: string | null;
  knownQualifiedQuantityTon: string | null;
  /** 待核对产量：已登记未确认，未入库、不计入计划完成量。 */
  pendingQualifiedQuantityTon?: string | null;
  hasPendingReview?: boolean;
  /** 预计不合格量（投入 − 合格），核对确认时按最终数量落地。 */
  expectedRejectedQuantityTon?: string | null;
  /** 当日不合格回库量：不合格品按原料入回库存的数量。 */
  rejectedQuantityTon?: string | null;
  /** 当日产出物料的库存快照，核对后页面直接显示。 */
  inventory?: {materialId: string; materialCode: string; materialName: string;
    physicalTon: string | null}[];
  blockingItems: {code: string; taskId?: string; message: string}[];
  missingItems: {code: string; message: string}[];
  /** 核对历史：新→旧。没核对过的日期为空。 */
  reviewHistory?: ReviewLogItem[];
}

/** 一次核对确认的留痕：谁、什么时候、核成多少、比上次推动了多少。 */
export interface ReviewLogItem {
  sequenceNo: number; reviewedOutputs: number;
  qualifiedQuantityTon: string | null; pendingQuantityTon: string | null;
  rejectedQuantityTon: string | null; changedQuantityTon: string | null;
  sourceRevision: number; reviewedBy: string | null; reviewedAt: string | null;
}

/** 松散映射：后端信封已由 requestApi 校验，这里只挑页面需要的字段。 */
function mapList<T>(value: unknown, map: (item: Record<string, unknown>) => T): {items: T[]; total: number} {
  const data = (value ?? {}) as Record<string, unknown>;
  const rawItems = Array.isArray(data.items) ? data.items : [];
  return {items: rawItems.map(item => map(item as Record<string, unknown>)), total: Number(data.total ?? 0)};
}

function s(value: unknown): string | null {
  return value == null || value === '' ? null : String(value);
}

function mapTask(value: Record<string, unknown>): TaskSummary {
  return {
    taskId: String(value.taskId), workshopId: String(value.workshopId),
    materialId: String(value.materialId), plannedDate: String(value.plannedDate),
    materialName: s(value.materialName), materialSpec: s(value.materialSpec),
    origin: s(value.origin) ?? 'PLANNED',
    sequenceNo: Number(value.sequenceNo),
    orderIds: Array.isArray(value.orderIds) ? value.orderIds.map(String) : [],
    orderNos: Array.isArray(value.orderNos) ? value.orderNos.map(String) : [],
    version: Number(value.version),
    plannedQualifiedTon: s(value.plannedQualifiedTon),
    actualQualifiedTon: s(value.actualQualifiedTon),
    varianceTon: s(value.varianceTon),
    completedPercent: s(value.completedPercent),
    pendingQualifiedTon: s(value.pendingQualifiedTon),
    hasPendingReview: Boolean(value.hasPendingReview),
    pendingDates: Array.isArray(value.pendingDates)
      ? value.pendingDates.map(item => String(item)) : [],
    executionState: String(value.executionState),
    weighingState: String(value.weighingState),
  };
}

/** 区间欠产汇总：只算已核对的合格量，避免把「还没称重」误报成「欠产」。 */
export interface TaskShortfall {
  /** 已核对合格量低于计划量的任务数。 */
  shortfallTaskCount: number;
  /** 这些任务的缺口合计（吨）。 */
  shortfallTon: string;
  /** 还没任何已核对产量的任务数（待统计，不算欠产）。 */
  pendingTaskCount: number;
}

export async function fetchTasks(query: {from?: string; to?: string; workshopId?: string;
  executionState?: string; taskState?: string; page?: number; pageSize?: number}, signal?: AbortSignal):
  Promise<ApiResult<{items: TaskSummary[]; total: number; shortfall: TaskShortfall | null}>> {
  const params = new URLSearchParams();
  // 起止区间：只给一端时按单日处理，两期都空则不限制日期。
  if (query.from) params.set('plannedFrom', query.from);
  if (query.to) params.set('plannedTo', query.to);
  if (query.workshopId) params.set('workshopId', query.workshopId);
  if (query.executionState) params.set('executionState', query.executionState);
  if (query.taskState) params.set('taskState', query.taskState);
  params.set('page', String(query.page ?? 1));
  params.set('pageSize', String(query.pageSize ?? 20));
  return requestApi(`/api/v1/production/tasks?${params}`, value => {
    const data = (value ?? {}) as Record<string, unknown>;
    const rawItems = Array.isArray(data.items) ? data.items : [];
    const raw = data.shortfall == null ? null : data.shortfall as Record<string, unknown>;
    return {
      items: rawItems.map(item => mapTask(item as Record<string, unknown>)),
      total: Number(data.total ?? 0),
      shortfall: raw ? {
        shortfallTaskCount: Number(raw.shortfallTaskCount ?? 0),
        shortfallTon: String(raw.shortfallTon ?? '0.000'),
        pendingTaskCount: Number(raw.pendingTaskCount ?? 0),
      } : null,
    };
  }, {signal});
}

/** 车间当日产能占用：建计划外任务前先看清还能排多少。 */
export interface DayCapacity {
  workshopId: string; productionDate: string;
  plannedTon: string; capacityTon: string | null; remainingTon: string | null;
}

export async function fetchDayCapacity(workshopId: string, date: string, signal?: AbortSignal):
  Promise<ApiResult<DayCapacity>> {
  return requestApi(`/api/v1/production/workshops/${workshopId}/days/${date}/capacity`, value => {
    const data = value as Record<string, unknown>;
    return {workshopId: String(data.workshopId), productionDate: String(data.productionDate),
      plannedTon: String(data.plannedTon ?? '0.000'),
      capacityTon: s(data.capacityTon), remainingTon: s(data.remainingTon)};
  }, {signal});
}

export async function fetchTaskDetail(taskId: string, signal?: AbortSignal): Promise<ApiResult<TaskDetail>> {
  return requestApi(`/api/v1/production/tasks/${taskId}`, value => {
    const data = value as Record<string, unknown>;
    return {...mapTask(data), planId: String(data.planId),
      plannedPlateTon: s(data.plannedPlateTon), plannedRodUseTon: s(data.plannedRodUseTon),
      materialName: s(data.materialName), materialSpec: s(data.materialSpec),
      orders: Array.isArray(data.orders) ? data.orders.map((o: Record<string, unknown>) => ({
        orderId: String(o.orderId), orderNo: String(o.orderNo), customerName: String(o.customerName),
        quantityKind: String(o.quantityKind), quantityTon: s(o.quantityTon),
        version: Number(o.version), productionResult: String(o.productionResult)})) : [],
      plateInputSummaryTon: s(data.plateInputSummaryTon),
      plateInputCount: Number(data.plateInputCount ?? 0),
      executions: Array.isArray(data.executions) ? data.executions.map((e: Record<string, unknown>) => ({
        recordId: String(e.recordId), actualDate: String(e.actualDate), startedAt: s(e.startedAt),
        stoppedAt: s(e.stoppedAt), operatorName: String(e.operatorName), version: Number(e.version)})) : [],
      handoverCount: Number(data.handoverCount ?? 0),
      reservations: Array.isArray(data.reservations) ? data.reservations.map((r: Record<string, unknown>) => ({
        reservationId: String(r.reservationId), materialId: String(r.materialId),
        reservedTon: s(r.reservedTon), remainingTon: s(r.remainingTon)})) : [],
      inventory: data.inventory ? data.inventory as TaskDetail['inventory'] : null,
      missingItems: Array.isArray(data.missingItems) ? data.missingItems.map(String) : [],
      availableActions: Array.isArray(data.availableActions) ? data.availableActions.map(String) : [],
    };
  }, {signal});
}

function mapTimeline(value: Record<string, unknown>): TimelineItem {
  return {
    recordType: String(value.recordType) as RecordType, recordId: String(value.recordId),
    actualDate: String(value.actualDate), recordedAt: s(value.recordedAt),
    workshopId: s(value.workshopId), materialId: s(value.materialId), taskId: s(value.taskId),
    operatorName: String(value.operatorName ?? ''), source: String(value.source ?? 'PLANNED'),
    productionGroupId: s(value.productionGroupId) ?? undefined,
    groupVersion: value.groupVersion == null ? undefined : Number(value.groupVersion),
    anchorActualDate: s(value.anchorActualDate) ?? undefined,
    quantityTon: s(value.quantityTon), sentQuantityTon: s(value.sentQuantityTon),
    receivedQuantityTon: s(value.receivedQuantityTon), orderId: s(value.orderId),
    voidedAt: s(value.voidedAt),
    startedAt: s(value.startedAt), stoppedAt: s(value.stoppedAt),
    rejectedQuantityTon: s(value.rejectedQuantityTon),
    inputQuantityTon: s(value.inputQuantityTon),
    reviewState: (s(value.reviewState) as TimelineItem['reviewState']) ?? null,
    pendingReview: Boolean(value.pendingReview),
    expectedRejectedQuantityTon: s(value.expectedRejectedQuantityTon),
    taskCompleted: Boolean(value.taskCompleted),
  };
}

export async function fetchRecords(query: {actualFrom?: string; actualTo?: string; workshopId?: string;
  recordType?: string; source?: string; taskId?: string; productionGroupId?: string; page?: number;
  pageSize?: number},
  signal?: AbortSignal): Promise<ApiResult<{items: TimelineItem[]; total: number}>> {
  const params = new URLSearchParams();
  if (query.actualFrom) params.set('actualFrom', query.actualFrom);
  if (query.actualTo) params.set('actualTo', query.actualTo);
  if (query.workshopId) params.set('workshopId', query.workshopId);
  if (query.recordType) params.set('recordType', query.recordType);
  if (query.source) params.set('source', query.source);
  if (query.taskId) params.set('taskId', query.taskId);
  if (query.productionGroupId) params.set('productionGroupId', query.productionGroupId);
  params.set('page', String(query.page ?? 1));
  params.set('pageSize', String(query.pageSize ?? 20));
  return requestApi(`/api/v1/production/records?${params}`, value => mapList(value, mapTimeline), {signal});
}

export async function fetchRecordDetail(recordType: string, recordId: string,
                                         signal?: AbortSignal): Promise<ApiResult<RecordDetailPayload>> {
  return requestApi(`/api/v1/production/records/${recordType}/${recordId}`, value => {
    const data = value as Record<string, unknown>;
    return {
      recordType: String(data.recordType), recordId: String(data.recordId),
      original: (data.original ?? null) as Record<string, unknown> | null,
      current: (data.current ?? null) as Record<string, unknown> | null,
      version: Number(data.version ?? 0),
      corrections: Array.isArray(data.corrections) ? data.corrections.map((c: Record<string, unknown>) => ({
        changeLogId: String(c.changeLogId), action: String(c.action), reason: s(c.reason),
        operatorName: String(c.operatorName ?? ''), recordedAt: s(c.recordedAt)})) : [],
      movement: (data.movement ?? null) as RecordDetailPayload['movement'],
      rejectedMovement: (data.rejectedMovement ?? null) as RecordDetailPayload['rejectedMovement'],
      reviewState: (s(data.reviewState) as RecordDetailPayload['reviewState']) ?? null,
      reviewedBy: s(data.reviewedBy), reviewedAt: s(data.reviewedAt),
      missingItems: Array.isArray(data.missingItems) ? data.missingItems.map(String) : [],
      handoverState: s(data.handoverState) ?? undefined, errorRate: s(data.errorRate),
      taskShares: Array.isArray(data.taskShares) ? data.taskShares.map((t: Record<string, unknown>) => ({
        taskId: String(t.taskId), quantityTon: String(t.quantityTon)})) : [],
      allocations: Array.isArray(data.allocations) ? data.allocations.map((a: Record<string, unknown>) => ({
        allocationId: String(a.allocationId), orderId: String(a.orderId), orderNo: String(a.orderNo),
        quantityTon: String(a.quantityTon), releasedTon: String(a.releasedTon)})) : [],
    };
  }, {signal});
}

export async function fetchDayStatus(workshopId: string, actualDate: string,
                                      signal?: AbortSignal): Promise<ApiResult<DayStatus>> {
  return requestApi(`/api/v1/production/workshops/${workshopId}/days/${actualDate}/record-status`, value => {
    const data = value as Record<string, unknown>;
    return {
      workshopId: String(data.workshopId), actualDate: String(data.actualDate),
      version: Number(data.version ?? 0), sourceRevision: Number(data.sourceRevision ?? 0),
      confirmedSourceRevision: data.confirmedSourceRevision == null ? null : Number(data.confirmedSourceRevision),
      recordsComplete: Boolean(data.recordsComplete), confirmedBy: s(data.confirmedBy),
      confirmedAt: s(data.confirmedAt), knownQualifiedQuantityTon: s(data.knownQualifiedQuantityTon),
      rejectedQuantityTon: s(data.rejectedQuantityTon),
      pendingQualifiedQuantityTon: s(data.pendingQualifiedQuantityTon),
      hasPendingReview: Boolean(data.hasPendingReview),
      expectedRejectedQuantityTon: s(data.expectedRejectedQuantityTon),
      inventory: Array.isArray(data.inventory) ? data.inventory.map((i: Record<string, unknown>) => ({
        materialId: String(i.materialId), materialCode: String(i.materialCode),
        materialName: String(i.materialName), physicalTon: s(i.physicalTon)})) : [],
      blockingItems: Array.isArray(data.blockingItems) ? data.blockingItems.map((b: Record<string, unknown>) => ({
        code: String(b.code), taskId: s(b.taskId) ?? undefined, message: String(b.message)})) : [],
      missingItems: Array.isArray(data.missingItems) ? data.missingItems.map((m: Record<string, unknown>) => ({
        code: String(m.code), message: String(m.message)})) : [],
      reviewHistory: Array.isArray(data.reviewHistory) ? data.reviewHistory.map(
        (r: Record<string, unknown>) => ({
          sequenceNo: Number(r.sequenceNo ?? 0), reviewedOutputs: Number(r.reviewedOutputs ?? 0),
          qualifiedQuantityTon: s(r.qualifiedQuantityTon), pendingQuantityTon: s(r.pendingQuantityTon),
          rejectedQuantityTon: s(r.rejectedQuantityTon), changedQuantityTon: s(r.changedQuantityTon),
          sourceRevision: Number(r.sourceRevision ?? 0), reviewedBy: s(r.reviewedBy),
          reviewedAt: s(r.reviewedAt)})) : [],
    };
  }, {signal});
}

/** 写入命令：统一 requestId + operatorName。 */
export async function postProduction(path: string, body: Record<string, unknown>): Promise<unknown> {
  const result = await requestApi<unknown>(path, value => value, {method: 'POST', body});
  return result.data;
}
