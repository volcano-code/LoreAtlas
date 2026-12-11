export class ApiError extends Error {
  status: number;
  requestId?: string;
  code?: string;

  constructor(message: string, status: number, requestId?: string, code?: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.requestId = requestId;
    this.code = code;
  }
}

const accountErrorMessages: Record<string, string> = {
  ENTITY_NOT_FOUND: "没有找到这个人物或派系，请从列表中重新选择。",
  ENTITY_CATEGORY_MISMATCH: "这个人物或派系不属于所选世界，请重新选择起点。",
  GRAPH_UNAVAILABLE: "部分书目关系或来源需要重新核对，图谱暂时无法展示。",
  SNAPSHOT_CAPACITY_EXCEEDED: "当前目录超出本次读取容量，请联系站点维护者。",
  RUN_NOT_FOUND: "没有找到这次运行，请返回运行记录列表重新选择。",
  RUN_ACTIVE: "执行正在清理，请稍后重试删除。当前记录仍然保留。",
  RUN_HISTORY_LIMIT: "当前账户已保留 100 条运行记录，请先删除不再需要的已结束记录。",
  RUN_ACCOUNT_BUSY: "当前账户已有 2 个进行中的任务，请等待完成或取消后再提交。",
  RUN_QUEUE_FULL: "推荐任务队列暂时已满，请稍后再试。",
  RUN_STREAM_LIMIT: "实时连接已达到容量，请稍后重新连接。运行记录仍保存在账户中。",
  RUN_INTERRUPTED: "本次执行已中断，可以查看已记录进度，或重新发起推荐。",
  ROUTE_UNAVAILABLE: "这条路线引用的书目或来源已变化，暂时无法预览。请稍后重新读取。",
  ROUTE_NOT_FOUND: "没有找到这条阅读路线，请返回路线列表重新选择。",
  READING_PLAN_STALE: "路线或书目信息已更新，请重新预览后再保存。",
  READING_PLAN_BLOCKED: "这条路线仍有中文版本缺口，请处理条件后重新预览。",
  READING_PLAN_LIMIT: "当前账户最多保存 20 条阅读计划，请先移除不再需要的计划。",
  READING_PLAN_NOT_FOUND: "没有找到这条阅读计划，请重新读取计划列表。",
  READING_PLAN_CAPACITY_EXCEEDED: "这条路线的书目资料超过单个计划容量，请选择较近的阅读目标。",
  CORRECTION_STALE: "书目或来源已更新，请重新读取当前书目并核对后再提交。",
  CORRECTION_LIMIT: "你的待审核提案已达到 20 条，请等待审核后再提交。",
  CORRECTION_REVIEWED: "此提案已经完成审核，请重新读取记录查看结果。",
  IDEMPOTENCY_CONFLICT: "本次提交标识已用于其他内容，请重新确认输入后再提交。",
  ADMIN_DISABLED: "尚未配置管理员凭据，当前无法进行审核或导入。",
  UNAUTHORIZED: "管理员凭据无效，请重新输入。",
  AUTH_REQUIRED: "登录状态已失效，请重新登录后继续。",
  INVALID_CREDENTIALS: "用户名或密码不正确，请重新输入。",
  USERNAME_TAKEN: "这个用户名已被使用，请换一个用户名。",
  CSRF_INVALID: "登录状态已更新，请重新确认当前账户后继续。",
  ORIGIN_FORBIDDEN: "当前访问地址暂不支持账户操作，请从站点的正式访问地址进入。",
  AUTH_RATE_LIMITED: "尝试过于频繁，请稍后再试。",
  VERSION_CONFLICT: "书架记录已发生变化，请刷新后再操作。",
  VERSION_EXHAUSTED: "这条书架记录暂时无法继续更新，请联系站点维护者。",
  SHELF_CAPACITY_EXCEEDED: "账户书架最多保存 500 部作品，请先移除一些记录。",
  WORK_NOT_FOUND: "没有找到这部作品，请重新查看书库。",
  EXCLUSION_CAPACITY_EXCEEDED: "需要排除的作品超过 500 部，请减少排除条件后重试。",
  AGENT_UNAVAILABLE: "推荐服务暂时不可用，请稍后重试。",
  AGENT_TIMEOUT: "本次推荐等待时间较长，请稍后重试。",
  AGENT_RESPONSE_INVALID: "本次推荐结果暂时无法读取，请重试。",
};

export async function apiFetch<T>(url: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers);
  if (!headers.has("Accept")) headers.set("Accept", "application/json");
  let response: Response;
  try {
    response = await fetch(url, {
      ...options,
      credentials: "same-origin",
      cache: "no-store",
      headers,
    });
  } catch (error) {
    if (error instanceof DOMException && error.name === "AbortError") throw error;
    throw new ApiError("暂时无法连接服务，请稍后重试。", 0);
  }
  if (response.ok && response.status === 204) return undefined as T;
  const body = await response.json().catch(() => null);
  if (!response.ok) {
    const code = body?.error?.code;
    const message = body?.error?.message ?? body?.detail;
    const fallback = response.status === 404
      ? "没有找到这条记录。"
      : response.status >= 500
        ? "服务暂时不可用，请稍后重试。"
        : "请求未成功，请检查输入条件。";
    throw new ApiError(
      (typeof code === "string" ? accountErrorMessages[code] : undefined) ?? (typeof message === "string" ? message : fallback),
      response.status,
      body?.requestId,
      body?.error?.code,
    );
  }
  if (body === null) throw new ApiError("服务返回了无法识别的数据，请稍后重试。", response.status);
  return body as T;
}
