export const directoryPageSizes = [12, 24, 48] as const;
export const defaultPageSize: number = directoryPageSizes[0];

function requestedSize(query: URLSearchParams) {
  const size = query.get('pageSize');
  return size === null ? defaultPageSize : directoryPageSizes.find(value => String(value) === size);
}

export function readDirectoryPage(query: URLSearchParams) {
  const pageSize = requestedSize(query);
  const rawPage = Number(query.get('page'));
  const valid = pageSize !== undefined && Number.isInteger(rawPage) && rawPage > 0 && rawPage <= 100_000;
  return { page: valid ? rawPage : 1, pageSize: pageSize ?? defaultPageSize };
}

// A page from an obsolete size has a different offset. Keep filters and detail IDs.
export function normalizeDirectoryPage(query: URLSearchParams) {
  if (requestedSize(query) === undefined) {
    query.delete('pageSize');
    query.delete('page');
  }
  return query;
}
