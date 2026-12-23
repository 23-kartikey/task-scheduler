package com.karti.task_scheduler.jobs;

import static org.junit.jupiter.api.Assertions.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class JobEngineTest {
    @Test void backoffCapsWithoutOverflow() {
        JobEngine engine=new JobEngine(null,new SimpleMeterRegistry(),2,2,2,60,1000,8000,2);
        try {
            assertTrue(engine.backoff(1)>=1000);
            assertTrue(engine.backoff(2)>=2000);
            assertEquals(8000,engine.backoff(40));
            assertEquals(8000,engine.backoff(Integer.MAX_VALUE));
        } finally { engine.shutdown(); }
    }
    @Test void invalidCapacityRejected() {
        assertThrows(IllegalArgumentException.class,()->new JobEngine(null,new SimpleMeterRegistry(),0,2,2,60,1000,8000,2));
    }
}
