package io.agentstudio.platform;

import java.util.LinkedHashMap;
import java.util.Objects;

/** Process-local optimizations only. Durable dispatch/cancellation records must never enter these caches. */
final class RuntimePreparationState {
    private RuntimePreparationState() {}

    /** Permanent stripes never remove a lock held by, or already handed to, a caller. */
    static final class Locks {
        private final Object[] stripes;
        Locks(int count) {
            if(count<1 || Integer.bitCount(count)!=1)throw new IllegalArgumentException("Lock count must be a power of two");
            stripes=new Object[count];
            for(int i=0;i<count;i++)stripes[i]=new Object();
        }
        Object forKey(String key) {
            int hash=Objects.requireNonNull(key).hashCode();hash^=hash>>>16;
            return stripes[hash & (stripes.length-1)];
        }
        int size(){return stripes.length;}
    }

    /** Only successful, externally reconstructible values. No loader/network call runs under this monitor. */
    static final class Cache<V> {
        private final int capacity;
        private final LinkedHashMap<String,V> values=new LinkedHashMap<>(16,0.75f,true);
        Cache(int capacity){if(capacity<1)throw new IllegalArgumentException("Cache capacity must be positive");this.capacity=capacity;}
        synchronized V get(String key){return values.get(key);}
        synchronized void put(String key,V value){
            values.put(Objects.requireNonNull(key),Objects.requireNonNull(value));
            while(values.size()>capacity){var entries=values.entrySet().iterator();entries.next();entries.remove();}
        }
        synchronized int size(){return values.size();}
    }
}
