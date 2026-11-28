/*
 *
 *  Copyright [ 2020 - 2024 ] Matthew Buckton
 *  Copyright [ 2024 - 2025 ] MapsMessaging B.V.
 *
 *  Licensed under the Apache License, Version 2.0 with the Commons Clause
 *  (the "License"); you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *      https://commonsclause.com/
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package io.mapsmessaging.utilities.threads.tasks;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class AdaptiveOffloadTest {

  private static final long QUIET_PERIOD = TimeUnit.MILLISECONDS.toNanos(10);

  @Test
  void singleSchedulerRetainsOffloadPreference() throws Exception {
    AtomicLong clock = new AtomicLong();
    verifyRetention(new SingleConcurrentTaskScheduler("adaptive") {
      @Override
      long nanoTime() {
        return clock.get();
      }

      @Override
      long offloadIdleNanos() {
        return QUIET_PERIOD;
      }
    }, clock);
  }

  @Test
  void prioritySchedulerRetainsOffloadPreference() throws Exception {
    AtomicLong clock = new AtomicLong();
    verifyRetention(new PriorityConcurrentTaskScheduler("adaptive", 3) {
      @Override
      long nanoTime() {
        return clock.get();
      }

      @Override
      long offloadIdleNanos() {
        return QUIET_PERIOD;
      }
    }, clock);
  }

  @Test
  void zeroQuietPeriodRestoresOriginalBehaviour() throws Exception {
    AtomicLong clock = new AtomicLong();
    ConcurrentTaskScheduler scheduler = new SingleConcurrentTaskScheduler("adaptive") {
      @Override
      long nanoTime() {
        return clock.get();
      }

      @Override
      long offloadIdleNanos() {
        return 0L;
      }
    };
    try {
      triggerOffload(scheduler, clock);
      assertSame(Thread.currentThread(), scheduler.submit((Callable<Thread>) Thread::currentThread).get(5, TimeUnit.SECONDS));
      assertEquals(1L, scheduler.getOffloadCount());
    } finally {
      scheduler.shutdownNow();
    }
  }

  private void verifyRetention(ConcurrentTaskScheduler scheduler, AtomicLong clock) throws Exception {
    Thread caller = Thread.currentThread();
    try {
      assertSame(caller, scheduler.submit((Callable<Thread>) Thread::currentThread).get(5, TimeUnit.SECONDS));
      assertEquals(0L, scheduler.getOffloadCount());
      triggerOffload(scheduler, clock);

      // Retention is measured from the end of the work, not the original handoff.
      clock.addAndGet(QUIET_PERIOD - 1);
      assertNotSame(caller, scheduler.submit((Callable<Thread>) Thread::currentThread).get(5, TimeUnit.SECONDS));
      awaitIdle(scheduler);
      assertEquals(2L, scheduler.getOffloadCount());

      Future<?> failure = scheduler.submit(() -> {
        throw new IllegalStateException("expected");
      });
      assertThrows(ExecutionException.class, () -> failure.get(5, TimeUnit.SECONDS));
      awaitIdle(scheduler);
      assertNotSame(caller, scheduler.submit((Callable<Thread>) Thread::currentThread).get(5, TimeUnit.SECONDS));
      awaitIdle(scheduler);

      clock.addAndGet(QUIET_PERIOD);
      assertSame(caller, scheduler.submit((Callable<Thread>) Thread::currentThread).get(5, TimeUnit.SECONDS));
      assertEquals(4L, scheduler.getOffloadCount());

      scheduler.shutdown();
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
      assertEquals(0L, scheduler.getOutstanding());
      assertThrows(RejectedExecutionException.class, () -> scheduler.submit(() -> {}));
    } finally {
      scheduler.shutdownNow();
    }
  }

  private void triggerOffload(ConcurrentTaskScheduler scheduler, AtomicLong clock) throws Exception {
    List<Integer> order = new ArrayList<>();
    List<Future<Thread>> tasks = new ArrayList<>();
    Thread caller = Thread.currentThread();
    scheduler.submit(() -> {
      for (int index = 0; index < 15; index++) {
        int sequence = index;
        tasks.add(scheduler.submit(() -> {
          ThreadLocalContext.validateDomain("adaptive");
          order.add(sequence);
          if (sequence == 14) {
            clock.addAndGet(2 * QUIET_PERIOD);
          }
          return Thread.currentThread();
        }));
      }
    }).get(5, TimeUnit.SECONDS);

    for (int index = 0; index < tasks.size(); index++) {
      Thread runner = tasks.get(index).get(5, TimeUnit.SECONDS);
      if (index < 9) {
        assertSame(caller, runner);
      } else {
        assertNotSame(caller, runner);
      }
    }
    awaitIdle(scheduler);
    assertEquals(1L, scheduler.getOffloadCount());
    assertEquals(15, order.size());
    for (int index = 0; index < order.size(); index++) {
      assertEquals(index, order.get(index));
    }
  }

  @Test
  void warmPriorityQueuePreservesPriorityAndSingleRunner() throws Exception {
    AtomicLong clock = new AtomicLong();
    PriorityConcurrentTaskScheduler scheduler = new PriorityConcurrentTaskScheduler("adaptive", 3) {
      @Override
      long nanoTime() {
        return clock.get();
      }

      @Override
      long offloadIdleNanos() {
        return QUIET_PERIOD;
      }
    };
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger active = new AtomicInteger();
    List<Integer> order = new ArrayList<>();
    try {
      triggerOffload(scheduler, clock);
      Future<?> blocker = scheduler.submit(() -> {
        assertEquals(1, active.incrementAndGet());
        entered.countDown();
        try {
          assertTrue(release.await(5, TimeUnit.SECONDS));
        } finally {
          active.decrementAndGet();
        }
        return null;
      }, 0);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      List<Future<?>> tasks = new ArrayList<>();
      int[] priorities = {2, 1, 0, 1, 0};
      for (int index = 0; index < priorities.length; index++) {
        int sequence = index;
        tasks.add(scheduler.submit(() -> {
          assertEquals(1, active.incrementAndGet());
          try {
            ThreadLocalContext.validateDomain("adaptive");
            order.add(sequence);
          } finally {
            active.decrementAndGet();
          }
          return null;
        }, priorities[index]));
      }
      scheduler.shutdown();
      assertFalse(scheduler.isTerminated());
      release.countDown();
      blocker.get(5, TimeUnit.SECONDS);
      for (Future<?> task : tasks) {
        task.get(5, TimeUnit.SECONDS);
      }
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
      assertEquals(List.of(2, 4, 1, 3, 0), order);
      assertEquals(0L, scheduler.getOutstanding());
    } finally {
      release.countDown();
      scheduler.shutdownNow();
    }
  }

  private void awaitIdle(ConcurrentTaskScheduler scheduler) throws InterruptedException {
    long start = System.nanoTime();
    while (scheduler.getOutstanding() != 0 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
      Thread.sleep(1);
    }
    assertEquals(0L, scheduler.getOutstanding());
    assertTrue(scheduler.isEmpty());
  }
}
