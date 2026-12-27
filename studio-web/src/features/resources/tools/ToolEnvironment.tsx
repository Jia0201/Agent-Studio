import {useEffect, useState} from 'react';
import {Check, Copy, Info, Search, X} from 'lucide-react';
import {
  Button, Dialog, DialogClose, DialogContent, DialogDescription, DialogTitle, DialogTrigger, Input,
} from '@/shared/ui';
import {kindKeys, kinds, type Kind} from './toolsApi';
import {ToolIcon} from './ToolIcon';
import packages from './runtimePackages.json';
import './toolEnvironment.css';

type Language = Exclude<Kind, 'http'>;
type Package = {name: string; version: string};

const runtimes = {
  java: {
    title: 'OpenJDK',
    entry: '在无包名的 Main 类中定义静态方法 main(JsonNode input)，返回可序列化为 JSON 对象的值。',
    builtin: 'Java 标准库可直接使用，如 java.util、java.time、java.math。JVM 最大堆内存 240 MiB。',
  },
  python: {
    title: 'Python',
    entry: '定义 def main(input)，接收字典并返回字典。不要额外打印内容。',
    builtin: 'Python 标准库可直接使用，如 json、datetime、math、re。',
  },
  node: {
    title: 'Node.js',
    entry: '用 CommonJS 编写 function main(input)，返回 JSON 对象。支持 async 函数。',
    builtin: '支持 Node.js 内置模块，如 node:path、node:buffer、node:util。',
  },
};

// The snapshot tracks package versions. These examples describe only direct dependencies.
const usage: Record<string, [string, string]> = {
  'poi-ooxml': ['Excel 读写', 'import org.apache.poi.xssf.usermodel.XSSFWorkbook;'],
  pdfbox: ['PDF 解析', 'import org.apache.pdfbox.Loader;'],
  'jackson-databind': ['JSON 处理', 'import com.fasterxml.jackson.databind.JsonNode;'],
  requests: ['HTTP 请求构造（禁网）', 'import requests'],
  pydantic: ['数据校验', 'from pydantic import BaseModel'],
  'python-dateutil': ['日期处理', 'from dateutil import parser'],
  pandas: ['表格分析', 'import pandas as pd'],
  numpy: ['数值计算', 'import numpy as np'],
  scipy: ['科学计算', 'import scipy'],
  matplotlib: ['图表绘制', 'import matplotlib.pyplot as plt'],
  openpyxl: ['Excel 读写', 'import openpyxl'],
  xlsxwriter: ['Excel 写入', 'import xlsxwriter'],
  'python-docx': ['Word 读写', 'from docx import Document'],
  pymupdf: ['PDF 处理', 'import pymupdf'],
  pdfplumber: ['PDF 表格提取', 'import pdfplumber'],
  reportlab: ['PDF 生成', 'from reportlab.pdfgen import canvas'],
  pillow: ['图像处理', 'from PIL import Image'],
  'opencv-python-headless': ['计算机视觉', 'import cv2'],
  exceljs: ['Excel 读写', "const ExcelJS = require('exceljs');"],
  'csv-parse': ['CSV 解析', "const { parse } = require('csv-parse/sync');"],
  docx: ['Word 生成', "const { Document } = require('docx');"],
  'pdf-lib': ['PDF 读写', "const { PDFDocument } = require('pdf-lib');"],
};

function ImportButton({name, example}: {name: string; example: string}) {
  const [state, setState] = useState<'idle'|'copied'|'failed'>('idle');
  useEffect(() => {
    if (state === 'idle') return;
    const timer = setTimeout(() => setState('idle'), 2000);
    return () => clearTimeout(timer);
  }, [state]);
  const label = state === 'copied' ? '已复制' : state === 'failed' ? '请手动复制' : '复制导入语句';
  return <Button type="button" size="sm" variant="ghost" className="tt-copy-import" aria-label={name + ' · ' + label}
    title={label} onClick={async () => {
      try {await navigator.clipboard.writeText(example); setState('copied');}
      catch {setState('failed');}
    }}>
    {state === 'idle' ? <Copy/> : state === 'copied' ? <Check/> : <span>请手动复制</span>}
  </Button>;
}

function PackageList({language}: {language: Language}) {
  const [search, setSearch] = useState('');
  const filter = search.trim().toLowerCase();
  const catalog = packages[language];
  const runtime = runtimes[language];
  const matches = ({name, version}: Package, direct: boolean) => {
    const labels = direct ? usage[name.toLowerCase()] : [];
    return [name, version, ...(labels ?? [])].join(' ').toLowerCase().includes(filter);
  };
  const direct = catalog.direct.filter(pkg => matches(pkg, true));
  const indirect = catalog.transitive.filter(pkg => matches(pkg, false));
  return <>
    <section className="tt-env-summary">
      <ToolIcon kind={language}/>
      <div>
        <h3>{runtime.title} {catalog.version}</h3>
        <p>Linux · 1 核 CPU · 512 MiB 内存 · 禁止联网 · 最长 30 秒</p>
      </div>
    </section>
    <div className="tt-env-details">
      <p><code>{kinds[language].file}</code> {runtime.entry}</p>
      <p>{runtime.builtin}</p>
      <p>源码和入参各限 16 KiB，输出限 32 KiB。仅支持单文件，不能在线安装依赖。</p>
    </div>
    <div className="tt-env-tools">
      <h3>预装库 <span>{catalog.direct.length}</span></h3>
      <label><Search/><Input type="search" placeholder="搜索库名、用途或导入语句" aria-label="搜索依赖库"
        value={search} onChange={event => setSearch(event.target.value)}/></label>
    </div>
    <div className="tt-env-list" key={filter} role="region" aria-label="已安装依赖" tabIndex={0}>
      {direct.length > 0 && <ul>{direct.map(({name, version}) => {
        const [description, example] = usage[name.toLowerCase()] ?? [];
        return <li key={name}>
          <div className="tt-env-package">
            <strong>{name}</strong><span>{version}</span><span>{description}</span>
          </div>
          {example && <div className="tt-env-example"><code>{example}</code><ImportButton name={name} example={example}/></div>}
        </li>;
      })}</ul>}
      {indirect.length > 0 && <details open={!!filter}>
        <summary>间接依赖（{indirect.length}）</summary>
        <p>由预装库引入，部分依赖仅供其内部使用。建议优先使用上方提供导入示例的库。</p>
        <ul>{indirect.map(({name, version}) =>
          <li key={name + '@' + version}><code>{name}</code><span>{version}</span></li>)}</ul>
      </details>}
      {!direct.length && !indirect.length && <div className="tt-env-empty" role="status">
        没有匹配的依赖库
        <Button size="sm" onClick={() => setSearch('')}>清除搜索</Button>
      </div>}
    </div>
  </>;
}

function HttpEnvironment() {
  return <>
    <section className="tt-env-summary">
      <ToolIcon kind="http"/>
      <div><h3>HTTP 请求</h3><p>平台直接发送请求，无需安装依赖库。</p></div>
    </section>
    <dl className="tt-env-http">
      <dt>请求地址</dt><dd>默认支持公网 HTTPS 443 端口。配置了连接清单时，仅允许清单内的接口。</dd>
      <dt>路径参数</dt><dd>在地址中用 <code>{'/orders/{id}'}</code> 声明参数。在试运行区填写 id，平台会替换路径中的占位符，并从查询参数或请求体中移除该字段。</dd>
      <dt>GET / DELETE</dt><dd>将字符串、数字和布尔值作为同名查询参数发送。DELETE 可能删除数据。</dd>
      <dt>PUT</dt><dd>以 JSON 对象发送请求体，可能修改数据。</dd>
      <dt>POST</dt><dd>默认使用 application/json。表单支持 multipart/form-data 和 application/x-www-form-urlencoded，可传字符串、数字、布尔值及其数组。数组按同名字段重复发送。</dd>
      <dt>文件上传</dt><dd>仅 multipart/form-data 支持。填写文件字段名后，每次发送 1 至 8 个文件，单个最多 1 MiB，合计最多 2 MiB。智能体使用当前轮附件的文件名数组。</dd>
      <dt>超时与响应</dt><dd>连接超时 3 秒，调用超时 10 秒。2xx 响应应为 JSON，最多 32 KiB。POST、PUT 和 DELETE 成功但无正文时返回实际状态码，如 <code>{'{"status": 204}'}</code>。</dd>
      <dt>访问限制</dt><dd>仅调用已授权的接口。不跟随重定向，不转发平台凭据或 Cookie。地址中请勿填写账号、密码或查询串。</dd>
    </dl>
  </>;
}

function EnvironmentContents({kind}: {kind: Kind}) {
  const [selected, setSelected] = useState(kind);
  return <>
    <div className="tt-heading">
      <DialogTitle>运行环境与依赖</DialogTitle>
      <DialogClose asChild><Button type="button" variant="ghost" size="icon" aria-label="关闭运行环境"><X/></Button></DialogClose>
    </div>
    <DialogDescription className="sr-only">查看运行限制和随沙箱镜像预装的依赖库。切换类型不会修改工具配置。</DialogDescription>
    <div className="segment tt-env-kinds" role="group" aria-label="查看运行环境">
      {kindKeys.map(key => <button type="button" key={key} aria-pressed={selected === key}
        className={selected === key ? 'active' : ''} onClick={() => setSelected(key)}>
        {kinds[key].label}
      </button>)}
    </div>
    {selected === 'http' ? <HttpEnvironment/> : <PackageList key={selected} language={selected}/>}
  </>;
}

export function ToolEnvironment({kind}: {kind: Kind}) {
  return <Dialog>
    <DialogTrigger asChild>
      <Button type="button" className="tt-env-trigger" size="sm" variant="ghost"><Info/>运行环境</Button>
    </DialogTrigger>
    <DialogContent className="tt-env">
      <EnvironmentContents kind={kind}/>
    </DialogContent>
  </Dialog>;
}
