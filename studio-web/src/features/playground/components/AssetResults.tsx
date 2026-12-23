import { useState } from 'react';
import { Download } from 'lucide-react';
import type { ArtifactView, RunView } from '@agent-studio/contracts/legacy/index';
import { errorText, post, pretty } from '@/shared/api/client';
import { Button, ErrorMessage } from '@/shared/ui';

export function StructuredResult({ run }: { run: RunView }) {
  if (
    run.snapshot.operation === 'embedding' &&
    run.result &&
    typeof run.result === 'object' &&
    !Array.isArray(run.result) &&
    Array.isArray(run.result.vectors)
  ) {
    const result = run.result as {
      vectors: number[][];
      dimensions: number;
      similarity: (number | null)[][];
      inputs: string[];
    };
    return (
      <div className="vector-results">
        <p className="hint">
          {result.vectors.length} 条输入 · {result.dimensions} 维
        </p>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>序号</th>
                <th>输入</th>
                <th>向量预览</th>
              </tr>
            </thead>
            <tbody>
              {result.vectors.map((vector, index) => (
                <tr key={index}>
                  <td>{index + 1}</td>
                  <td className="vector-input">{result.inputs[index]}</td>
                  <td className="mono">
                    [
                    {vector
                      .slice(0, 5)
                      .map((value) => value.toFixed(4))
                      .join(', ')}
                    {vector.length > 5 ? ', …' : ''}]
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <h3>余弦相似度</h3>
        <div className="table-wrap">
          <table className="similarity-table">
            <thead>
              <tr>
                <th>输入</th>
                {result.inputs.slice(0, 12).map((_input, index) => (
                  <th key={index}>{index + 1}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {result.similarity.slice(0, 12).map((row, index) => (
                <tr key={index}>
                  <td>{index + 1}</td>
                  {row.slice(0, 12).map((value, column) => (
                    <td key={column}>
                      {value == null ? '未定义' : value.toFixed(4)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <p className="hint">
          {result.inputs.length > 12
            ? '矩阵预览前 12 条；导出运行记录可获取完整数据。'
            : '零向量的相似度显示“未定义”。'}
        </p>
        <details>
          <summary>完整向量数据</summary>
          <pre className="json-output result-json">{pretty(run.result)}</pre>
        </details>
      </div>
    );
  }

  if (run.snapshot.operation === 'rerank' && Array.isArray(run.result)) {
    const results = run.result as {
      index: number;
      score: number;
      document: string;
    }[];
    return (
      <div className="table-wrap">
        <table className="rerank-table">
          <thead>
            <tr>
              <th>排名</th>
              <th>原文序号</th>
              <th>相关性分数</th>
              <th>文档</th>
            </tr>
          </thead>
          <tbody>
            {results.map((result, index) => (
              <tr key={result.index}>
                <td>{index + 1}</td>
                <td>{result.index + 1}</td>
                <td>{result.score.toFixed(6)}</td>
                <td className="vector-input">{result.document}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    );
  }

  return <pre className="json-output result-json">{pretty(run.result)}</pre>;
}

export function AssetResults({
  assets,
  notify,
  refresh,
}: {
  assets: ArtifactView[];
  notify: (message: string) => void;
  refresh: () => void;
}) {
  const [busy, setBusy] = useState<string>();

  return (
    <div className="asset-results">
      {assets.map((asset) => (
        <figure key={asset.id} className="asset-result">
          {asset.status === 'ready' ? (
            <>
              {asset.mime.startsWith('image/') ? (
                <img
                  src={`/api/artifacts/${asset.id}`}
                  alt={asset.name}
                  loading="lazy"
                />
              ) : asset.mime.startsWith('audio/') ? (
                <audio
                  controls
                  preload="metadata"
                  src={`/api/artifacts/${asset.id}`}
                >
                  浏览器不支持音频播放
                </audio>
              ) : asset.mime.startsWith('video/') ? (
                <video
                  controls
                  preload="metadata"
                  src={`/api/artifacts/${asset.id}`}
                >
                  浏览器不支持视频播放
                </video>
              ) : null}
              <figcaption>
                <span>
                  {asset.name} · {(asset.size / 1024).toFixed(1)} KB
                </span>
                <a
                  href={`/api/artifacts/${asset.id}?download=1`}
                  download={asset.name}
                  className="btn quiet"
                >
                  <Download />
                  下载
                </a>
              </figcaption>
              <details>
                <summary>资产校验信息</summary>
                <p className="mono break-all">SHA-256：{asset.sha256}</p>
              </details>
            </>
          ) : (
            <div className="archive-error">
              <ErrorMessage message="模型结果已生成，资产归档失败" />
              <p className="hint">重试只恢复资产保存，不重新发起模型生成。</p>
              <Button
                disabled={busy === asset.id}
                onClick={async () => {
                  setBusy(asset.id);
                  try {
                    await post(`/artifacts/${asset.id}/retry`);
                    refresh();
                    notify('资产归档已恢复');
                  } catch (error) {
                    notify(errorText(error));
                  } finally {
                    setBusy(undefined);
                  }
                }}
              >
                重试归档
              </Button>
            </div>
          )}
        </figure>
      ))}
    </div>
  );
}
