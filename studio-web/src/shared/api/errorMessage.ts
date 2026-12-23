export const serviceUnavailable = '服务暂时不可用，请稍后再试～';

// Older gateways sometimes put the machine-readable code inside the message.
export function messageCode(message: string) {
  return /^(?:操作未完成[（(])?([A-Z][A-Z0-9_]+)[）)]?$/.exec(message.trim())?.[1];
}

const technicalMessage = /\b[A-Z][A-Z0-9]*_[A-Z0-9_]+\b|\bHTTP(?:\/[\d.]+)?\s*[:：]?\s*[45]\d\d\b|(?:状态码|错误码|请求失败|返回码)\s*[:：]?\s*[45]\d\d\b|[（(]\s*[45]\d\d\s*[)）]|^\s*[45]\d\d\b|<!doctype|<html|https?:\/\/|(?:Exception|Error):/;
const genericMessage = /^(?:操作未完成|请求未完成|此功能服务尚未接入|服务暂时?不可用)(?:[，。～]|$)/;

export function displayError(message: string | undefined) {
  const value = message?.trim();
  if (!value || !/\p{Script=Han}/u.test(value) || technicalMessage.test(value) || genericMessage.test(value)) {
    return serviceUnavailable;
  }
  return value;
}
