export const serviceUnavailable = '服务暂时不可用，请稍后再试～';
export const experienceNotFound = '体验链接无效或已下线，请确认链接。';
export const connectionExpired = '连接已过期，请重新授权。';

// The gateway rejected the session before a turn could be submitted.
export function rejectedBeforeSend(status: number, code: string) {
  return status === 503 && code === 'GRANTED_REGISTRATION_UNAVAILABLE';
}

// Only display local copy. The same failure may come from a proxy, the API or a model.
export function channelMessage(status: number, code: string) {
  if (rejectedBeforeSend(status, code)) return '消息未发送，智能体暂时不可用，请稍后再试。';
  if (status >= 500) return serviceUnavailable;
  if (status === 401) return connectionExpired;
  if (status === 429) return '操作过于频繁，请稍后再试。';
  if (status === 413) return '提交内容过大，请减少文字或附件。';
  switch (code) {
    case 'KNOWLEDGE_VERIFIED_MEMBER_REQUIRED':
      return '此智能体需要访问知识库，请登录工作台后从智能体验中预览。';
    case 'KNOWLEDGE_SCOPE_DENIED':
    case 'KNOWLEDGE_VERSION_CONFLICT':
      return '知识库或访问权限已变更，请检查智能体绑定的知识库。';
    case 'WORKSPACE_FORBIDDEN':
      return '当前账号无权访问此工作空间，请确认所选空间。';
    case 'EXPERIENCE_AUDIENCE_DENIED':
    case 'EXPERIENCE_ORIGIN_REQUIRED':
    case 'EXPERIENCE_BROWSER_REQUEST_REQUIRED':
    case 'MOBILE_AUDIENCE_DENIED':
    case 'MOBILE_ORIGIN_DENIED':
      return '当前打开方式不受支持，请从原应用重新进入。';
    case 'EXPERIENCE_ID_INVALID':
    case 'EXPERIENCE_NOT_FOUND':
    case 'EXPERIENCE_UNPUBLISHED':
      return experienceNotFound;
    case 'MOBILE_PRESENTATION_CHANGED':
    case 'MOBILE_APPLICATION_MISMATCH':
    case 'EXPERIENCE_SCOPE_CHANGED':
    case 'EXPERIENCE_ACCESS_MODE_MISMATCH':
    case 'EXPERIENCE_ACCESS_MODE_CHANGED':
      return '体验配置或授权已变更，请重新连接。';
    case 'EXPERIENCE_SESSION_NOT_FOUND':
    case 'MOBILE_SESSION_NOT_FOUND':
    case 'SESSION_NOT_FOUND':
      return '未找到该会话，请重新选择。';
    case 'INPUT_LENGTH':
      return '消息需为1至32768个字符。';
    case 'AGENT_NOT_PUBLISHED':
    case 'HOME_NOT_PUBLISHED':
      return '体验尚未发布，请联系管理员。';
    case 'IDEMPOTENCY_CONFLICT':
      return '本次提交与原消息不一致，请先核对会话记录。';
    default:
      return status === 403 ? '当前操作未获授权，请重新连接后再试。' : serviceUnavailable;
  }
}

// The shared attachment validator throws plain Error instances without a code.
const fileHints = new Set([
  '每轮最多选择 8 个文件。',
  '请使用简短的文件名，去掉路径、隐藏字符和首尾空格。',
  '暂不支持此文件类型。',
  'Office、ZIP 和 BIN 需要已授权的文件工具。当前可上传文本、图片和 PDF。',
  '文件名重复，请先重命名。文件名不区分大小写。',
  '单个文件不能超过 1 MiB。',
  '本轮文件总大小不能超过 2 MiB。',
  '当前会话不支持附件。',
  '文件已变化，请重新选择。',
  '请将文本文件保存为 UTF-8 后重新选择。',
  '文件标识无效，请重新读取会话。',
  '文件下载未获确认，请重新读取会话。',
  '下载内容不完整。',
  '下载文件与原记录不一致。',
]);

export function localErrorMessage(error: unknown) {
  return error instanceof Error && fileHints.has(error.message) ? error.message : serviceUnavailable;
}
