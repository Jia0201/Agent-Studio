import { S3Client,ListObjectsV2Command,HeadObjectCommand,GetObjectCommand,DeleteObjectCommand } from '@aws-sdk/client-s3';
import { Upload } from '@aws-sdk/lib-storage';
import { Readable } from 'node:stream';
import type { Env } from './env';
import { AppError } from './security';
export const categories=['images','videos','thumbnails','audio','attachments','avatars'] as const;
export type AssetCategory=typeof categories[number];
export function storageDate(date=new Date()){return new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit'}).format(date);}
export function objectKey(input:{environment:'dev'|'test'|'prod';accountId:string;sessionId:string;date:string;category:AssetCategory;assetId:string;ext:string}){
  const date=new Date(input.date+'T00:00:00Z');
  if(!['dev','test','prod'].includes(input.environment)||![input.accountId,input.sessionId,input.assetId].every(v=>/^[a-f0-9]{8}-[a-f0-9]{4}-[1-8][a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(v))||!/^\d{4}-\d{2}-\d{2}$/.test(input.date)||Number.isNaN(date.valueOf())||date.toISOString().slice(0,10)!==input.date||!categories.includes(input.category)||!/^[a-z0-9]{2,8}$/.test(input.ext))throw new AppError(400,'资产路径字段无效');
  return `${input.environment}/accounts/${input.accountId}/sessions/${input.sessionId}/${input.category==='avatars'?input.date.replaceAll('-','/'):input.date}/${input.category}/${input.assetId}.${input.ext}`;
}
export interface ObjectInfo{size:number;etag:string|null;mime:string|null}
export interface StorageService{ready():Promise<void>;put(key:string,body:Readable,mime:string):Promise<ObjectInfo>;head(key:string):Promise<ObjectInfo>;read(key:string,range?:string):Promise<{body:Readable;size:number;contentRange?:string;etag:string|null;mime:string|null}>;delete(key:string):Promise<void>;close():void;}
export class MinioStorage implements StorageService{
  private client?:S3Client;
  constructor(private env:Env){if(env.MINIO_ENDPOINT&&env.MINIO_ACCESS_KEY&&env.MINIO_SECRET_KEY)this.client=new S3Client({endpoint:env.MINIO_ENDPOINT,region:env.MINIO_REGION,forcePathStyle:true,credentials:{accessKeyId:env.MINIO_ACCESS_KEY,secretAccessKey:env.MINIO_SECRET_KEY},maxAttempts:1,requestChecksumCalculation:'WHEN_REQUIRED',responseChecksumValidation:'WHEN_REQUIRED',requestHandler:{connectionTimeout:5000,requestTimeout:30000}});}
  private api(){if(!this.client)throw new AppError(503,'MinIO 配置缺失，资产存储不可用','STORAGE_UNAVAILABLE');return this.client;}
  private target(key:string){const prefix={development:'dev',test:'test',production:'prod'}[this.env.APP_ENV];if(!key.startsWith(prefix+'/accounts/')||key.includes('..'))throw new AppError(403,'对象不属于当前环境');return {Bucket:'studio',Key:key};}
  async ready(){const prefix={development:'dev',test:'test',production:'prod'}[this.env.APP_ENV];try{await this.api().send(new ListObjectsV2Command({Bucket:'studio',Prefix:prefix+'/accounts/',MaxKeys:1}));}catch{throw new AppError(503,'MinIO 桶前缀不可访问，未回退到本地存储','STORAGE_UNAVAILABLE');}}
  async put(key:string,body:Readable,mime:string){
    if(this.env.APP_ENV==='test'&&!this.env.MINIO_TEST_WRITE_ENABLED)throw new AppError(403,'MinIO 测试前缀写入尚未授权');
    const upload=new Upload({client:this.api(),params:{...this.target(key),Body:body,ContentType:mime},queueSize:2,partSize:5*1024*1024,leavePartsOnError:false});
    try{await upload.done();return await this.head(key);}catch(error){await upload.abort().catch(()=>{});body.destroy();if(error instanceof AppError)throw error;throw new AppError(503,'MinIO 写入失败，已保留待重试资产记录','STORAGE_UNAVAILABLE');}
  }
  async head(key:string){try{const r=await this.api().send(new HeadObjectCommand(this.target(key)));return {size:r.ContentLength??0,etag:r.ETag??null,mime:r.ContentType??null};}catch{throw new AppError(503,'MinIO 对象信息暂不可用','STORAGE_UNAVAILABLE');}}
  async read(key:string,range?:string){
    if(range&&!/^bytes=(?:\d+-\d*|-\d+)$/.test(range))throw new AppError(416,'仅支持单段字节范围');
    try{const r=await this.api().send(new GetObjectCommand({...this.target(key),...(range?{Range:range}:{})}));if(!r.Body)throw new AppError(503,'MinIO 返回空对象');return {body:r.Body as Readable,size:r.ContentLength??0,contentRange:r.ContentRange,etag:r.ETag??null,mime:r.ContentType??null};}
    catch(error){if((error as {$metadata?:{httpStatusCode:number}}).$metadata?.httpStatusCode===416)throw new AppError(416,'请求字节范围不可满足');if(error instanceof AppError)throw error;throw new AppError(503,'MinIO 对象读取失败','STORAGE_UNAVAILABLE');}
  }
  async delete(key:string){if(this.env.APP_ENV==='test'&&!this.env.MINIO_TEST_WRITE_ENABLED)throw new AppError(403,'测试对象删除未授权');try{await this.api().send(new DeleteObjectCommand(this.target(key)));}catch{throw new AppError(503,'MinIO 删除失败，记录保持可恢复状态');}}
  close(){this.client?.destroy();}
}
