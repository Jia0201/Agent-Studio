import {describe,it,expect,vi} from 'vitest';
import {WakeupLoop} from '../../packages/domain/worker-wakeup';

describe('Worker 通知唤醒和低频补偿',()=>{
  it('持续通知不能不断推迟已安排的扫描',async()=>{
    vi.useFakeTimers();const work=vi.fn(async()=>{}),loop=new WakeupLoop(work,vi.fn());
    try{
      await loop.start();loop.wake();
      await vi.advanceTimersByTimeAsync(100);loop.wake();
      await vi.advanceTimersByTimeAsync(100);loop.wake();
      await vi.advanceTimersByTimeAsync(50);expect(work).toHaveBeenCalledTimes(2);
    }finally{await loop.close();vi.useRealTimers();}
  });
  it('空闲一分钟最多补偿两次，通知立即唤醒且去重',async()=>{
    vi.useFakeTimers();const work=vi.fn(async()=>{}),loop=new WakeupLoop(work,vi.fn());
    try{
      await loop.start();expect(work).toHaveBeenCalledTimes(1);
      await vi.advanceTimersByTimeAsync(29999);expect(work).toHaveBeenCalledTimes(1);
      await vi.advanceTimersByTimeAsync(30001);expect(work).toHaveBeenCalledTimes(3);
      for(let i=0;i<30;i++)loop.wake();await vi.advanceTimersByTimeAsync(250);
      expect(work).toHaveBeenCalledTimes(4);
      await loop.close();await vi.advanceTimersByTimeAsync(60000);expect(work).toHaveBeenCalledTimes(4);
    }finally{await loop.close();vi.useRealTimers();}
  });
  it('通知在扫描中到达不会丢失、不会并发扫描，出错仍有补偿',async()=>{
    vi.useFakeTimers();let finish!:()=>void;const error=vi.fn();
    const work=vi.fn().mockImplementationOnce(()=>new Promise<void>(r=>{finish=r;})).mockRejectedValueOnce(new Error('offline')).mockResolvedValue(undefined);
    const loop=new WakeupLoop(work,error);
    try{
      const starting=loop.start();loop.wake();loop.wake();await vi.advanceTimersByTimeAsync(1000);expect(work).toHaveBeenCalledTimes(1);
      finish();await starting;await vi.advanceTimersByTimeAsync(250);expect(work).toHaveBeenCalledTimes(2);expect(error).toHaveBeenCalledTimes(1);
      await vi.advanceTimersByTimeAsync(30000);expect(work).toHaveBeenCalledTimes(3);
    }finally{await loop.close();vi.useRealTimers();}
  });
});
