/**
 * @format
 */

import { AppRegistry, AppState } from 'react-native';
import App from './App';
import { name as appName } from './app.json';
import { CLOUD_ENABLED } from './src/config/features';
import { CloudCommandService } from './src/utils/CloudCommandService';
import { CloudSyncService } from './src/utils/CloudSyncService';

AppRegistry.registerComponent(appName, () => App);

/**
 * Cloud heartbeat & real-time WebSocket wake handler for when FreeKiosk is backgrounded
 * (External App mode).
 *
 * React Native stops dispatching JS timers once the activity pauses, so the 30s
 * heartbeat interval in CloudSyncService simply stops running and the cloud reports the
 * device offline after two minutes. KioskWatchdogService starts this task on its own
 * native ticker, and CloudWebSocketManager starts it immediately with force=true when a
 * real-time server push frame arrives while backgrounded.
 */
AppRegistry.registerHeadlessTask(
  'CloudHeartbeat',
  () => async (taskData) => {
    if (!CLOUD_ENABLED) return;
    const action = taskData?.action;
    const force = Boolean(taskData?.force);
    try {
      await CloudSyncService.ensureWebSocket();
      if (action === 'poll_commands' || action === 'poll_updates') {
        await CloudCommandService.poll();
        return;
      }
      // In the foreground the JS interval sends routine heartbeats; only honor forced wakes.
      if (!force && AppState.currentState === 'active') return;
      await CloudSyncService.sendHeartbeat(undefined, { force });
    } catch {
      // Never throw out of a headless task: it would be logged as a crash and the
      // next tick retries anyway.
    }
  },
);
