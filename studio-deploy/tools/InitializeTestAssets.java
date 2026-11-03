import java.nio.file.*;
import io.minio.*;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Explicit creation of the authorized isolated bucket. No bucket policy or legacy objects changed. */
class InitializeTestAssets {
 public static void main(String[] args)throws Exception{
  if(args.length!=1)throw new IllegalArgumentException("Private asset configuration path required");
  var config=new ObjectMapper().readTree(Path.of(args[0]).toFile());String bucket=config.path("bucket").asText();
  if(!bucket.equals("agent-studio-v2-test"))throw new IllegalArgumentException("Refusing non-test bucket");
  var client=MinioClient.builder().endpoint(config.path("endpoint").asText()).credentials(config.path("accessKey").asText(),config.path("secretKey").asText()).region("us-east-1").build();
  if(!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()))client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
  System.out.println("Isolated private asset bucket ready; legacy buckets and objects untouched");
  System.exit(0);
 }
}
