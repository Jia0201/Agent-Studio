import './page-loading.css';

/** A loading boundary for an unresolved route or an empty list, never a refetch. */
export function PageLoading({ label = '正在加载页面…', rows = 5 }: {
  label?: string;
  rows?: number;
}) {
  return (
    <div className="studio-page-loading" role="status" aria-busy="true">
      <span>{label}</span>
      <div aria-hidden="true">
        {Array.from({ length: rows }, (_, index) => <i key={index} />)}
      </div>
    </div>
  );
}
