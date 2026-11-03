// 只控制普通用户的实验入口，保留向量后端及历史数据。
export const ENABLE_VECTOR = (import.meta as ImportMeta & {env:Record<string,string>}).env.VITE_ENABLE_VECTOR === 'true';
export const isVectorOperation = (operation: string) => operation === 'embedding' || operation === 'rerank';
