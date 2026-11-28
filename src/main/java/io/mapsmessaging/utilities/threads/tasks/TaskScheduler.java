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

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * This interface defines the standard Task Scheduler functions
 *
 *  @since 1.0
 *  @author Matthew Buckton
 *  @version 1.0
 */
public interface TaskScheduler extends ExecutorService {

  /**
   * Submits a task without starting an inline runner on the submitting thread.
   * If a runner already owns the queue, the task is queued for that runner.
   */
  <T> Future<T> submitAsync(Callable<T> task);

  boolean isEmpty();

  long getOutstanding();
  long getTotalTasksQueued();
  long getOffloadCount();
  long getMaxOutstanding();

}
