package io.agentstudio.platform.bootstrap;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Operation names are fixed in the pointcut. Arguments, results and exception messages are private.
 */
@Aspect
final class BusinessTiming {
    private static final Logger LOG = LoggerFactory.getLogger(BusinessTiming.class);
    private final LongAdder completed = new LongAdder();
    private final LongAdder failed = new LongAdder();

    @Around(
            "execution(public * io.agentstudio.platform.persistence.ConfigurationStore.save(..)) ||"
                + " execution(public *"
                + " io.agentstudio.platform.persistence.ConfigurationStore.get(..)) ||"
                + " execution(public *"
                + " io.agentstudio.platform.persistence.ConfigurationStore.list(..))")
    public Object measure(ProceedingJoinPoint call) throws Throwable {
        long started = System.nanoTime();
        boolean success = false;
        try {
            Object result = call.proceed();
            success = true;
            return result;
        } finally {
            (success ? completed : failed).increment();
            LOG.info(
                    "platform_configuration_action operation={} outcome={} durationMs={}",
                    call.getSignature().getName(),
                    success ? "ok" : "failed",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    long completed() {
        return completed.sum();
    }

    long failed() {
        return failed.sum();
    }
}
