import { ChevronLeft, ChevronRight } from 'lucide-react';
import { Button, Select } from './primitives';
import { directoryPageSizes } from '../lib/pagination';
import './directory-pagination.css';

export { defaultPageSize, directoryPageSizes } from '../lib/pagination';

type Props = {
  label: string;
  page: number;
  pageSize: number;
  onPage: (page: number) => void;
  onPageSize: (size: number) => void;
  loading?: boolean;
  error?: string;
  className?: string;
} & ({ total: number; hasNext?: never } | { total?: never; hasNext: boolean });

export function DirectoryPagination({
  label, total, hasNext, page, pageSize, onPage, onPageSize, loading, error, className,
}: Props) {
  if (total === 0 && !error && page === 1) return null;
  const pages = total === undefined || error ? undefined : Math.max(1, Math.ceil(total / pageSize));
  const canAdvance = pages === undefined ? hasNext : page < pages;
  return (
    <nav className={['directory-pagination', className].filter(Boolean).join(' ')} aria-label={label + '分页'}>
      {total !== undefined && <span>{error ? '数量未读取' : `共 ${total} 项`}</span>}
      <Select aria-label={label + '每页数量'} value={pageSize} disabled={loading}
        onValueChange={value => {
          const size = directoryPageSizes.find(item => item === Number(value));
          if (size && size !== pageSize) onPageSize(size);
        }}>
        {directoryPageSizes.map(size => <option key={size} value={size}>每页 {size} 项</option>)}
      </Select>
      <div>
        <Button size="icon" aria-label={label + '上一页'} disabled={loading || page <= 1} onClick={() => onPage(page - 1)}>
          <ChevronLeft />
        </Button>
        <span aria-live="polite" aria-atomic="true">{pages === undefined ? `第 ${page} 页` : `${page} / ${pages}`}</span>
        <Button size="icon" aria-label={label + '下一页'} disabled={loading || !canAdvance} onClick={() => onPage(page + 1)}>
          <ChevronRight />
        </Button>
      </div>
    </nav>
  );
}
