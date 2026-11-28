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

import io.mapsmessaging.utilities.threads.context.ContextTaskScheduler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.junit.jupiter.api.Assertions.*;

class AsyncSubmissionTest {

  @Test
  void coldSingleSchedulerOffloadsImmediately() throws Exception {
    verifyColdAsync(new SingleConcurrentTaskScheduler("async"));
  }

  @Test
  void coldPrioritySchedulerOffloadsImmediately() throws Exception {
    verifyColdAsync(new PriorityConcurrentTaskScheduler("async", 3));
  }

  @Test
  void coldContextSchedulerOffloadsImmediately() throws Exception {
    verifyColdAsync(new ContextTaskScheduler("async"));
  }

  private void verifyColdAsync(TaskScheduler scheduler) throws Exception {
    Thread caller = Thread.currentThread();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try {
      Future<Thread> result = scheduler.submitAsync(() -> {
        ThreadLocalContext.validateDomain("async");
        entered.countDown();
        assertTrue(release.await(5, TimeUnit.SECONDS));
        return Thread.currentThread();
      });
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertFalse(result.isDone());
      assertEquals(1L, scheduler.getOffloadCount());
      release.countDown();
      assertNotSame(caller, result.get(5, TimeUnit.SECONDS));
      scheduler.shutdown();
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
      assertEquals(0L, scheduler.getOutstanding());
      assertEquals(1L, scheduler.getTotalTasksQueued());
      assertThrows(RejectedExecutionException.class, () -> scheduler.submitAsync(() -> 1));
    } finally {
      release.countDown();
      scheduler.shutdownNow();
    }
  }

  @Test
  void explicitOffloadWorksWithRetentionDisabledAndLeavesOrdinarySubmitInline() throws Exception {
    SingleConcurrentTaskScheduler scheduler = new SingleConcurrentTaskScheduler("async") {
      @Override
      long offloadIdleNanos() {
        return 0L;
      }
    };
    Thread caller = Thread.currentThread();
    try {
      assertSame(caller, scheduler.submit(() -> Thread.currentThread()).get(5, TimeUnit.SECONDS));
      assertNotSame(caller, scheduler.submitAsync(() -> Thread.currentThread()).get(5, TimeUnit.SECONDS));
      long start = System.nanoTime();
      while (scheduler.getOutstanding() != 0 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
        Thread.sleep(1);
      }
      assertEquals(0L, scheduler.getOutstanding());
      assertSame(caller, scheduler.submit(() -> Thread.currentThread()).get(5, TimeUnit.SECONDS));
      assertEquals(1L, scheduler.getOffloadCount());
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void busyPriorityQueueSharesOrderingCancellationAndFailureHandling() throws Exception {
    PriorityTaskScheduler scheduler = new PriorityConcurrentTaskScheduler("async", 3);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger active = new AtomicInteger();
    List<Integer> order = new ArrayList<>();
    try {
      assertThrows(IllegalArgumentException.class, () -> scheduler.submitAsync(() -> 1, -1));
      assertThrows(IllegalArgumentException.class, () -> scheduler.submitAsync(() -> 1, 3));
      Future<?> blocker = scheduler.submitAsync(() -> {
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
      Future<Integer> low = scheduler.submitAsync(() -> record(active, order, 1), 2);
      Future<Integer> high = scheduler.submit(() -> record(active, order, 2), 0);
      Future<Integer> highAsync = scheduler.submitAsync(() -> record(active, order, 3), 0);
      Future<Integer> cancelled = scheduler.submitAsync(() -> record(active, order, 4), 1);
      assertTrue(cancelled.cancel(false));
      Future<?> failure = scheduler.submitAsync(() -> {
        throw new IllegalStateException("expected");
      }, 1);
      Future<Integer> middle = scheduler.submitAsync(() -> record(active, order, 5), 1);
      scheduler.shutdown();
      assertFalse(scheduler.isTerminated());
      assertThrows(RejectedExecutionException.class, () -> scheduler.submitAsync(() -> 1, 0));
      release.countDown();
      blocker.get(5, TimeUnit.SECONDS);
      assertEquals(2, high.get(5, TimeUnit.SECONDS).intValue());
      assertEquals(3, highAsync.get(5, TimeUnit.SECONDS).intValue());
      assertEquals(5, middle.get(5, TimeUnit.SECONDS).intValue());
      assertEquals(1, low.get(5, TimeUnit.SECONDS).intValue());
      assertThrows(CancellationException.class, () -> cancelled.get(5, TimeUnit.SECONDS));
      assertThrows(ExecutionException.class, () -> failure.get(5, TimeUnit.SECONDS));
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
      assertEquals(List.of(2, 3, 5, 1), order);
      assertEquals(0L, scheduler.getOutstanding());
      assertEquals(1L, scheduler.getOffloadCount());
      assertEquals(7L, scheduler.getTotalTasksQueued());
    } finally {
      release.countDown();
      scheduler.shutdownNow();
    }
  }

  private int record(AtomicInteger active, List<Integer> order, int value) {
    assertEquals(1, active.incrementAndGet());
    try {
      ThreadLocalContext.validateDomain("async");
      order.add(value);
      return value;
    } finally {
      active.decrementAndGet();
    }
  }

  @Test
  void concurrentMixedSubmissionsHaveOneRunnerAndNoLostOrDuplicateTasks() throws Exception {
    verifyConcurrentSubmissions(new SingleConcurrentTaskScheduler("async"));
    verifyConcurrentSubmissions(new PriorityConcurrentTaskScheduler("async", 3));
  }

  private void verifyConcurrentSubmissions(TaskScheduler scheduler) throws Exception {
    int producerCount = 4;
    int tasksPerProducer = 250;
    int total = producerCount * tasksPerProducer;
    AtomicInteger active = new AtomicInteger();
    AtomicIntegerArray seen = new AtomicIntegerArray(total);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService producers = Executors.newFixedThreadPool(producerCount);
    try {
      List<Future<List<Future<Integer>>>> submissions = new ArrayList<>();
      for (int producer = 0; producer < producerCount; producer++) {
        int offset = producer * tasksPerProducer;
        submissions.add(producers.submit(() -> {
          assertTrue(start.await(5, TimeUnit.SECONDS));
          List<Future<Integer>> results = new ArrayList<>();
          for (int index = 0; index < tasksPerProducer; index++) {
            int id = offset + index;
            java.util.concurrent.Callable<Integer> task = () -> {
              assertEquals(1, active.incrementAndGet());
              try {
                ThreadLocalContext.validateDomain("async");
                assertEquals(1, seen.incrementAndGet(id));
                return id;
              } finally {
                active.decrementAndGet();
              }
            };
            results.add((index & 1) == 0 ? scheduler.submitAsync(task) : scheduler.submit(task));
          }
          return results;
        }));
      }
      start.countDown();
      for (Future<List<Future<Integer>>> submission : submissions) {
        for (Future<Integer> task : submission.get(10, TimeUnit.SECONDS)) {
          task.get(10, TimeUnit.SECONDS);
        }
      }
      scheduler.shutdown();
      assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS));
      for (int index = 0; index < total; index++) {
        assertEquals(1, seen.get(index));
      }
      assertEquals(0L, scheduler.getOutstanding());
      assertEquals(total, scheduler.getTotalTasksQueued());
    } finally {
      start.countDown();
      producers.shutdownNow();
      scheduler.shutdownNow();
    }
  }
}
