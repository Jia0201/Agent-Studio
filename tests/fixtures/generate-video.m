// 生成有效 H.264 视频 fixture；仅开发时使用 macOS 系统框架，运行测试无需编译器。
// clang -fobjc-arc -framework AVFoundation -framework Foundation -framework CoreVideo -framework CoreMedia tests/fixtures/generate-video.m -o /tmp/ai-studio-generate-video
#import <AVFoundation/AVFoundation.h>
#import <Foundation/Foundation.h>
int main(int argc, const char *argv[]) { @autoreleasepool {
  if (argc != 2) return 1;
  NSError *error = nil;
  AVAssetWriter *writer = [[AVAssetWriter alloc] initWithURL:[NSURL fileURLWithPath:@(argv[1])] fileType:AVFileTypeMPEG4 error:&error];
  AVAssetWriterInput *input = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeVideo outputSettings:@{AVVideoCodecKey:AVVideoCodecTypeH264,AVVideoWidthKey:@32,AVVideoHeightKey:@32}];
  AVAssetWriterInputPixelBufferAdaptor *adaptor = [AVAssetWriterInputPixelBufferAdaptor assetWriterInputPixelBufferAdaptorWithAssetWriterInput:input sourcePixelBufferAttributes:@{(NSString *)kCVPixelBufferPixelFormatTypeKey:@(kCVPixelFormatType_32ARGB),(NSString *)kCVPixelBufferWidthKey:@32,(NSString *)kCVPixelBufferHeightKey:@32}];
  [writer addInput:input]; if (![writer startWriting]) return 2; [writer startSessionAtSourceTime:kCMTimeZero];
  for(int frame=0; frame<8; frame++) {
    while(!input.readyForMoreMediaData) [NSThread sleepForTimeInterval:0.005];
    CVPixelBufferRef buffer; CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, adaptor.pixelBufferPool, &buffer);
    CVPixelBufferLockBaseAddress(buffer, 0); memset(CVPixelBufferGetBaseAddress(buffer), frame*20, CVPixelBufferGetDataSize(buffer)); CVPixelBufferUnlockBaseAddress(buffer, 0);
    BOOL appended = [adaptor appendPixelBuffer:buffer withPresentationTime:CMTimeMake(frame, 2)]; CVPixelBufferRelease(buffer); if(!appended) return 3;
  }
  [input markAsFinished]; dispatch_semaphore_t done = dispatch_semaphore_create(0); [writer finishWritingWithCompletionHandler:^{dispatch_semaphore_signal(done);}]; dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
  if(writer.status != AVAssetWriterStatusCompleted) return 4;
  puts("已生成有效 H.264 MP4 测试视频"); return 0;
} }
