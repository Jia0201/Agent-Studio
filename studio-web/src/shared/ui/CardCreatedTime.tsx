import { formatDate } from '@/shared/api/client';

export function CardCreatedTime({ value }: { value?: string }) {
  if (!value || !Number.isFinite(Date.parse(value))) return <span>暂无创建时间</span>;
  return (
    <time dateTime={value} title={'创建时间 ' + new Date(value).toLocaleString('zh-CN')}>
      <span className="sr-only">创建时间</span>{formatDate(value)}
    </time>
  );
}
