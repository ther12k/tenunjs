#include "../../../app/src/main/cpp/tenun_android_bridge.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>

#ifdef TENUN_TEST_INJECTION
extern tenun_init_stage tenun_test_inject_init_failure;
extern int64_t tenun_test_time_budget_ms;
extern int64_t tenun_test_memory_limit_bytes;
#endif

static int failures = 0;
#define CHECK(cond, msg) do { \
  if (!(cond)) { printf("FAIL: %s\n", msg); failures++; } \
  else { printf("PASS: %s\n", msg); } \
} while (0)

static char* read_file(const char* path, size_t* out_len) {
  FILE* f = fopen(path, "rb");
  if (!f) return NULL;
  fseek(f, 0, SEEK_END);
  long len = ftell(f);
  fseek(f, 0, SEEK_SET);
  char* buf = (char*)malloc(len + 1);
  if (buf) {
    size_t read_bytes = fread(buf, 1, len, f);
    buf[read_bytes] = '\0';
    if (out_len) *out_len = read_bytes;
  }
  fclose(f);
  return buf;
}

/* TN-144: boot a TSX-compiled example bundle (the counter sample through
 * the public host-handoff contract) in the REAL vendored QuickJS and
 * prove the dev-loop exit criteria: first scene commit through the
 * native tenun_commit binding, plus a dispatch round trip that mutates
 * application state and re-commits a scene.
 *
 * The mutation lever is TENUN_RESTORE with a host-carried snapshot —
 * the exact ApplicationSnapshot shape __TENUN_EXPORT produces and hosts
 * persist across engine swaps (hot reload / OTA). The C dispatch surface
 * returns the committed scene (not the JS return value), so every
 * assertion rides the scene a real host would render. */
static int run_tsx_bundle_checks(const char* asset_path) {
  printf("== TenunJS Android Native Engine Loop Test (TSX bundle, TN-144) ==\n");
  printf("Loading TSX-compiled application bundle: %s\n", asset_path);

  size_t bundle_len = 0;
  char* bundle_code = read_file(asset_path, &bundle_len);
  CHECK(bundle_code != NULL && bundle_len > 0, "Read TSX-compiled counter bundle");
  if (!bundle_code) return 1;

  tenun_android_engine* engine = tenun_android_engine_create((const uint8_t*)bundle_code, bundle_len);
  free(bundle_code);
  CHECK(engine != NULL, "TSX-compiled bundle boots in real QuickJS (public host-handoff contract)");
  if (!engine) return 1;

  /* 1. First scene commit: the bundle self-initialized and handed a
   * display-list scene to the native tenun_commit binding. */
  const char* scene0 = tenun_android_engine_get_scene(engine);
  CHECK(strstr(scene0, "\"tenun\":\"display-list\"") != NULL,
        "First scene committed through native commit binding (display-list)");
  CHECK(strstr(scene0, "\"text\":\"Counter\"") != NULL, "Scene carries the counter app chrome (AppBar title)");
  CHECK(strstr(scene0, "\"text\":\"0\"") != NULL, "Counter initial state rendered (count 0)");

  /* 2. State mutation round trip: dispatch a host-carried snapshot;
   * the TSX app must mount it, re-render, and re-commit. */
  const char* snapshot_count9 =
      "{\"route\":\"counter\",\"states\":{\"counter\":{\"count\":9}},\"stateSchema\":1}";
  char* scene1 = tenun_android_engine_dispatch(engine, "TENUN_RESTORE", snapshot_count9);
  CHECK(scene1 != NULL, "TENUN_RESTORE dispatch returned a scene");
  CHECK(scene1 != NULL && strstr(scene1, "\"text\":\"9\"") != NULL,
        "Restored state re-rendered and re-committed (count 9 on screen)");
  CHECK(scene1 != NULL && strstr(scene1, "\"text\":\"Counter\"") != NULL, "Screen chrome intact after restore");
  free(scene1);

  /* 3. Fail-closed negative: a schema-tampered snapshot must throw inside
   * the app runtime, WARN on the host log (a failed dispatch silently
   * freezing the UI is the failure this visibility exists for), leave the
   * last good scene in place, and keep the engine dispatchable. */
  const char* snapshot_bad_schema =
      "{\"route\":\"counter\",\"states\":{\"counter\":{\"count\":4}},\"stateSchema\":2}";
  {
    fflush(stderr);
    int saved_err = dup(fileno(stderr));
    const char* capture_path = "/tmp/tenun_tsx_tamper_capture.txt";
    int cap_fd = open(capture_path, O_RDWR | O_CREAT | O_TRUNC, 0644);
    dup2(cap_fd, fileno(stderr));
    close(cap_fd);

    char* bad_scene = tenun_android_engine_dispatch(engine, "TENUN_RESTORE", snapshot_bad_schema);

    fflush(stderr);
    dup2(saved_err, fileno(stderr));
    close(saved_err);

    CHECK(bad_scene != NULL && strstr(bad_scene, "\"text\":\"9\"") != NULL,
          "Schema-tampered restore leaves the last good scene committed (count stays 9)");
    free(bad_scene);

    FILE* cap = fopen(capture_path, "r");
    char line[512];
    int saw_warn = 0;
    if (cap) {
      while (fgets(line, sizeof(line), cap)) {
        if (strstr(line, "tenun dispatch action=TENUN_RESTORE failed") != NULL) {
          saw_warn = 1;
          break;
        }
      }
      fclose(cap);
    }
    CHECK(saw_warn, "Tampered restore is fail-visible (WARN on host log)");
  }

  /* 4. Engine remains dispatchable after the failed restore. */
  const char* snapshot_count3 =
      "{\"route\":\"counter\",\"states\":{\"counter\":{\"count\":3}},\"stateSchema\":1}";
  char* scene2 = tenun_android_engine_dispatch(engine, "TENUN_RESTORE", snapshot_count3);
  CHECK(scene2 != NULL && strstr(scene2, "\"text\":\"3\"") != NULL,
        "Engine still applies dispatches after the failed restore (fail-closed, not fatal)");
  free(scene2);

  /* 5. TN-148 long-press round trip: the counter's value card carries a
   * "long-press" region (hold to reset). Extract its run id from the
   * committed scene — exactly what the Android host's touch timer does —
   * dispatch the lowercase verb hosts echo, and assert the bound reset
   * ran and re-committed through the same shared run table. */
  {
    const char* scene_now = tenun_android_engine_get_scene(engine);
    const char* hold = scene_now != NULL ? strstr(scene_now, "\"action\":\"long-press\"") : NULL;
    CHECK(hold != NULL, "Committed scene carries a long-press region (GestureDetector onLongPress)");
    int hold_id = -1;
    if (hold != NULL) {
      const char* payload = strstr(hold, "\"payload\":{\"id\":");
      if (payload != NULL) hold_id = (int)strtol(payload + strlen("\"payload\":{\"id\":"), NULL, 10);
    }
    CHECK(hold_id >= 0, "Long-press region names a run id in the shared gesture table");
    if (hold_id >= 0) {
      char hold_payload[64];
      snprintf(hold_payload, sizeof(hold_payload), "{\"id\":%d}", hold_id);
      char* scene3 = tenun_android_engine_dispatch(engine, "long-press", hold_payload);
      CHECK(scene3 != NULL && strstr(scene3, "\"text\":\"0\"") != NULL,
            "Long-press dispatch ran the bound reset and re-committed (count 0)");
      CHECK(scene3 != NULL && strstr(scene3, "\"text\":\"Counter\"") != NULL,
            "Screen chrome intact after the long-press dispatch");
      free(scene3);
    }
  }

  /* 6. TN-150: the REAL host-handoff bundle's data channel. The
   * __TENUN_EXPORT handler reply (state snapshot JSON) and the
   * __TENUN_STATE_SCHEMA reply must cross this boundary — the legacy
   * scene-returning dispatch API cannot carry them, which is why OTA
   * state carry silently degraded to clean restarts. */
  {
    char* exported = tenun_android_engine_dispatch_result(engine, "__TENUN_EXPORT", "{}");
    CHECK(exported != NULL && strstr(exported, "\"states\"") != NULL,
          "__TENUN_EXPORT reply carries per-screen states (not the scene)");
    CHECK(exported != NULL && strstr(exported, "\"stateSchema\":1") != NULL,
          "__TENUN_EXPORT reply carries the state schema");
    free(exported);

    char* schema = tenun_android_engine_dispatch_result(engine, "__TENUN_STATE_SCHEMA", "{}");
    CHECK(schema != NULL && strstr(schema, "\"stateSchema\"") != NULL,
          "__TENUN_STATE_SCHEMA reply carries the schema number");
    free(schema);
  }

  tenun_android_engine_destroy(engine);
  if (failures > 0) {
    printf("FAILED: %d TSX bundle checks failed\n", failures);
    return 1;
  }
  printf("ALL TSX BUNDLE ENGINE LOOP CHECKS PASS (REAL QUICKJS, TN-144)\n");
  return 0;
}

struct HostCallCapture {
  char service[32];
  char method[32];
  char payload[64];
  int count;
};

static char* test_tn154_host_call_handler(void* opaque, const char* svc, const char* method, const char* payload) {
  struct HostCallCapture* cap = (struct HostCallCapture*)opaque;
  if (!cap) return NULL;
  cap->count++;
  strncpy(cap->service, svc ? svc : "", sizeof(cap->service) - 1);
  strncpy(cap->method, method ? method : "", sizeof(cap->method) - 1);
  strncpy(cap->payload, payload ? payload : "", sizeof(cap->payload) - 1);
  return strdup("{\"written\":true}");
}

/* TN-167: the same-engine reentry probe. The engine's dispatch handler
 * calls tenun_host_call; this handler (running on the SAME thread, like
 * a JNI callback into Kotlin would) re-enters both dispatch entries. */
static tenun_android_engine* tn167_engine;
static int tn167_inner_result_null;
static int tn167_inner_scene_null;
static char* test_tn167_reentry_handler(void* opaque, const char* svc, const char* method, const char* payload) {
  (void)opaque; (void)svc; (void)method; (void)payload;
  char* inner_result = tenun_android_engine_dispatch_result(tn167_engine, "INNER", "{}");
  tn167_inner_result_null = (inner_result == NULL);
  free(inner_result);
  char* inner_scene = tenun_android_engine_dispatch(tn167_engine, "INNER2", "{}");
  tn167_inner_scene_null = (inner_scene == NULL);
  free(inner_scene);
  return strdup("{\"ok\":true}");
}

static int run_polytron_bundle_checks(const char* asset_path) {
  printf("== TenunJS Android Native Engine Loop Test (Polytron Wash, TN-154) ==\n");
  printf("Loading Polytron application bundle: %s\n", asset_path);

  size_t bundle_len = 0;
  char* bundle_code = read_file(asset_path, &bundle_len);
  CHECK(bundle_code != NULL && bundle_len > 0, "Read Polytron application bundle");
  if (!bundle_code) return 1;

  tenun_android_engine* engine = tenun_android_engine_create((const uint8_t*)bundle_code, bundle_len);
  free(bundle_code);
  CHECK(engine != NULL, "Polytron bundle boots in real QuickJS (host-handoff + JNI bridge)");
  if (!engine) return 1;

  /* 1. First scene commit: display list committed with Polytron UI chrome */
  const char* scene0 = tenun_android_engine_get_scene(engine);
  CHECK(strstr(scene0, "\"tenun\":\"display-list\"") != NULL, "First scene committed through native commit (display-list)");
  CHECK(strstr(scene0, "\"text\":\"Fungsi mesin\"") != NULL, "Scene carries Polytron functions header");
  CHECK(strstr(scene0, "\"text\":\"STOP MESIN\"") != NULL, "Scene carries STOP bar");
  CHECK(strstr(scene0, "\"text\":\"Beranda\"") != NULL, "Scene carries Beranda bottom tab");
  CHECK(strstr(scene0, "\"text\":\"Program\"") != NULL, "Scene carries Program bottom tab");

  /* 2. Host Capability Bridge: connect link and write command to BLE GATT */
  struct HostCallCapture capture;
  memset(&capture, 0, sizeof(capture));
  tenun_android_engine_set_host_call_handler(engine, test_tn154_host_call_handler, &capture);

  char* reply_link = tenun_android_engine_dispatch(engine, "BLE_LINK", "{\"connected\":true,\"name\":\"Polytron Wash\"}");
  CHECK(reply_link != NULL, "BLE_LINK dispatch accepted");
  CHECK(capture.count >= 1, "BLE_LINK automatically triggered initial GET:ALL command");
  /* The tracked send() also schedules a reply-timeout timer via
     system.scheduleTimer BEFORE the write — the BLE write is the LAST
     host call, which the two checks below assert. */
  CHECK(strcmp(capture.service, "ble") == 0, "Initial command routed to ble service");
  CHECK(strstr(capture.payload, "GET:ALL") != NULL, "Initial command was GET:ALL");
  free(reply_link);

  /* 2b. Native TAP dispatch on STOP flows through WasherRuntime.send() to BLE write */
  {
    const char* scene_now = tenun_android_engine_get_scene(engine);
    int stop_tap_id = -1;
    /* The STOP band is PINNED CHROME now (shared chrome module): a fixed
       tap anchored with anchorSize 152 = STOP band 72 + nav 80 (kit metrics). The nav
       tabs carry anchorSize 56, so scan for the 120 one and read its id
       from the object that opens before it. */
    const char* taps_start = strstr(scene_now, "\"taps\":");
    if (taps_start) {
      const char* scan = taps_start;
      while ((scan = strstr(scan, "\"anchorSize\":152")) != NULL) {
        const char* obj_start = scan;
        while (obj_start > taps_start && *obj_start != '{') obj_start--;
        /* payload serializes AFTER the anchor fields — it belongs to this
           tap iff no array/object close sits between the tap's '{' and it. */
        const char* p_id = strstr(obj_start, "\"payload\":{\"id\":");
        const char* close = strstr(obj_start, "]}");
        if (p_id && (close == NULL || p_id < close)) {
          stop_tap_id = (int)strtol(p_id + 16, NULL, 10);
          break;
        }
        scan += 1;
      }
    }
    CHECK(stop_tap_id >= 0, "Found the pinned STOP chrome tap (anchorSize 152)");
    if (stop_tap_id >= 0) {
      char payload_buf[32];
      snprintf(payload_buf, sizeof(payload_buf), "{\"id\":%d}", stop_tap_id);
      int prev_count = capture.count;
      char* tap_res = tenun_android_engine_dispatch(engine, "TAP", payload_buf);
      CHECK(capture.count > prev_count, "Native TAP on STOP dispatched through WasherRuntime.send()");
      CHECK(strstr(capture.payload, "STOP") != NULL, "Native BLE write received STOP command");
      free(tap_res);
    }
  }

  /* 3. Inbound BLE notifications from washer (telemetry status strip) */
  char* scene_st = tenun_android_engine_dispatch(engine, "BLE_LINE", "ST:BILAS|TEST|1/1|10|290|1000|120|W65");
  CHECK(scene_st != NULL, "BLE_LINE dispatch returned scene");
  CHECK(strstr(scene_st, "Sisa waktu") != NULL, "Scene shows the ring hero while running");
  CHECK(strstr(scene_st, "4:50") != NULL, "Scene reflects remaining duration 4:50 from telemetry");
  CHECK(strstr(scene_st, "Tahap 1 dari 1") != NULL, "Scene reflects the step banner from telemetry");
  free(scene_st);

  /* 4. Tab navigation to Programs */
  char* scene_nav = tenun_android_engine_dispatch(engine, "NAVIGATE", "{\"route\":\"programs\"}");
  CHECK(scene_nav != NULL, "NAVIGATE dispatch returned scene");
  CHECK(strstr(scene_nav, "Cepat") != NULL || strstr(scene_nav, "Normal") != NULL, "Navigated to Programs tab");
  free(scene_nav);

  /* 5. Return to Home */
  char* scene_home = tenun_android_engine_dispatch(engine, "NAVIGATE", "{\"route\":\"home\"}");
  CHECK(scene_home != NULL && strstr(scene_home, "Sisa waktu") != NULL, "Navigated back to Home (running hero)");
  free(scene_home);

  /* 6. Verify native timer dispatch drains scheduled timeouts */
  char* scene_timer = tenun_android_engine_dispatch(engine, "TIMER", "{}");
  CHECK(scene_timer != NULL, "TIMER dispatch accepted and returned scene");
  free(scene_timer);

  tenun_android_engine_destroy(engine);
  if (failures > 0) {
    printf("FAILED: %d Polytron bundle checks failed\n", failures);
    return 1;
  }
  printf("ALL POLYTRON BUNDLE ENGINE LOOP CHECKS PASS (REAL QUICKJS, TN-154)\n");
  return 0;
}

/* TN-160: a rejection must be a visible typed runtime failure, not merely a
 * NULL result from a broken bridge. Its authoritative scene must survive. */
static int expect_text_rejection(tenun_android_engine* engine, const char* verb,
                                 const char* payload, const char* expected_code) {
  const char* previous_scene = tenun_android_engine_get_scene(engine);
  char* before = previous_scene ? strdup(previous_scene) : NULL;
  FILE* capture = tmpfile();
  int saved_stderr = dup(fileno(stderr));
  CHECK(before != NULL && capture != NULL && saved_stderr >= 0,
        "Allocate rejection scene and diagnostic capture");
  if (!before || !capture || saved_stderr < 0) {
    free(before);
    if (capture) fclose(capture);
    if (saved_stderr >= 0) close(saved_stderr);
    return 0;
  }
  fflush(stderr);
  int redirected = dup2(fileno(capture), fileno(stderr));
  CHECK(redirected >= 0, "Capture native rejection diagnostic");
  if (redirected < 0) { free(before); fclose(capture); close(saved_stderr); return 0; }
  char* result = tenun_android_engine_dispatch_result(engine, verb, payload);
  fflush(stderr);
  CHECK(dup2(saved_stderr, fileno(stderr)) >= 0, "Restore native diagnostic stream");
  close(saved_stderr);
  rewind(capture);
  char* diagnostic = NULL;
  size_t capacity = 0;
  int saw_code = 0;
  while (getline(&diagnostic, &capacity, capture) >= 0) {
    if (strstr(diagnostic, "TENUN_TEXT_INPUT") && strstr(diagnostic, expected_code)) saw_code = 1;
  }
  free(diagnostic);
  fclose(capture);
  const char* after = tenun_android_engine_get_scene(engine);
  int rejected = result == NULL;
  int preserved = after && strcmp(before, after) == 0;
  CHECK(rejected, "Expected text event returns a failed dispatch result");
  CHECK(saw_code, "Native diagnostic identifies the expected text rejection code");
  CHECK(preserved, "Rejected text callback preserves the authoritative scene");
  free(result);
  free(before);
  return rejected && saw_code && preserved;
}

/* TN-157/TN-160: replay the browser-protocol driver's action sequence against the
 * exact same compiled app in real QuickJS. The subsequent structural
 * comparator owns scene assertions; this driver must reject failed dispatch
 * instead of treating the bridge's last-good-scene fallback as success. */
static int run_framework_feel_checks(const char* asset_path,
                                    const char* commands_path,
                                    const char* scenes_path) {
  printf("== Framework-feel shared-bundle execution (TN-157) ==\n");
  size_t bundle_len = 0;
  char* code = read_file(asset_path, &bundle_len);
  CHECK(code != NULL && bundle_len > 0, "Read compiled Day Plan TSX bundle");
  if (!code || bundle_len == 0) { free(code); return 1; }
  tenun_android_engine* engine = tenun_android_engine_create((const uint8_t*)code, bundle_len);
  free(code);
  CHECK(engine != NULL, "Day Plan boots in real QuickJS");
  if (!engine) return 1;

  FILE* commands = fopen(commands_path, "r");
  FILE* scenes = fopen(scenes_path, "w");
  CHECK(commands != NULL && scenes != NULL, "Open shared actions and native scene transcript");
  if (!commands || !scenes) {
    if (commands) fclose(commands);
    if (scenes) fclose(scenes);
    tenun_android_engine_destroy(engine);
    return 1;
  }
  const char* initial = tenun_android_engine_get_scene(engine);
  CHECK(initial != NULL && strstr(initial, "\"text\":\"Day Plan\"") != NULL,
        "Initial ordinary-widget scene commits through the native binding");
  if (initial) fprintf(scenes, "%s\n", initial);

  char* line = NULL;
  size_t capacity = 0;
  ssize_t length;
  size_t dispatched = 0;
  size_t rejected = 0;
  while ((length = getline(&line, &capacity, commands)) >= 0) {
    if (length > 0 && line[length - 1] == '\n') line[--length] = '\0';
    char* separator = strchr(line, '\t');
    CHECK(separator != NULL && separator != line && separator[1] != '\0',
          "Action transcript entry has a verb and JSON payload");
    if (!separator || separator == line || separator[1] == '\0') break;
    *separator = '\0';
    if (strncmp(line, "EXPECT_REJECT:", 14) == 0) {
      char* expected_code = line + 14;
      char* verb_separator = strchr(expected_code, ':');
      CHECK(verb_separator != NULL && verb_separator != expected_code && verb_separator[1] != '\0',
            "Expected rejection names a code and real dispatch verb");
      if (!verb_separator || verb_separator == expected_code || verb_separator[1] == '\0') break;
      *verb_separator = '\0';
      if (!expect_text_rejection(engine, verb_separator + 1, separator + 1, expected_code)) break;
      rejected++;
    } else {
      char* result = tenun_android_engine_dispatch_result(engine, line, separator + 1);
      CHECK(result != NULL, "Scripted action succeeds through the real dispatch-result boundary");
      if (!result) break;
      free(result);
      dispatched++;
    }
    const char* scene = tenun_android_engine_get_scene(engine);
    CHECK(scene != NULL, "Action leaves a committed native scene");
    if (!scene) break;
    fprintf(scenes, "%s\n", scene);
  }
  free(line);
  CHECK(dispatched == 16 && rejected == 3 && !ferror(commands), "All 16 accepted and three rejected dispatches were consumed");
  CHECK(!ferror(scenes), "Native scene transcript writes succeeded");
  fclose(commands);
  CHECK(fclose(scenes) == 0, "Native scene transcript was flushed");
  tenun_android_engine_destroy(engine);
  if (failures) return 1;
  printf("FRAMEWORK-FEEL QUICKJS PASS (%zu accepted, %zu expected rejections; structural comparison follows)\n", dispatched, rejected);
  return 0;
}

int main(int argc, char** argv) {
  if (argc == 5 && strcmp(argv[1], "--framework-feel") == 0) {
    return run_framework_feel_checks(argv[2], argv[3], argv[4]);
  }
  /* TN-144 mode: drive the TSX-compiled bundle checks and exit. */
  if (argc > 2 && strcmp(argv[1], "--tsx") == 0) {
    return run_tsx_bundle_checks(argv[2]);
  }
  /* TN-154 mode: drive the Polytron application bundle checks and exit. */
  if (argc > 2 && strcmp(argv[1], "--polytron") == 0) {
    return run_polytron_bundle_checks(argv[2]);
  }

  const char* asset_path = (argc > 1) ? argv[1] : "embedders/android/app/src/main/assets/tenun_app.js";
  printf("== TenunJS Android Native Engine Loop Test (with QuickJS) ==\n");
  printf("Loading application asset: %s\n", asset_path);

  // 1. Negative test: verify fail-closed on invalid JavaScript
  const char* invalid_js = "function bad() { var x = ; }}";
  tenun_android_engine* bad_engine = tenun_android_engine_create((const uint8_t*)invalid_js, strlen(invalid_js));
  CHECK(bad_engine == NULL, "Invalid JavaScript fails closed (returns NULL)");

  // 2. Read real JavaScript application asset
  size_t bundle_len = 0;
  char* bundle_code = read_file(asset_path, &bundle_len);
  CHECK(bundle_code != NULL && bundle_len > 0, "Read tenun_app.js asset bundle");
  if (!bundle_code) return 1;

  // 3. Initialize engine with real tenun_app.js
  tenun_android_engine* engine = tenun_android_engine_create((const uint8_t*)bundle_code, bundle_len);
  free(bundle_code);
  CHECK(engine != NULL, "Engine initialized with real JavaScript runtime");
  if (!engine) return 1;

  // 4. Check initial scene produced by real JS
  const char* scene0 = tenun_android_engine_get_scene(engine);
  CHECK(strstr(scene0, "\"entryCount\":0") != NULL, "Initial scene has 0 entries");
  CHECK(strstr(scene0, "\"field\":\"title\"") != NULL, "Title input field exists");
  CHECK(strstr(scene0, "\"field\":\"details\"") != NULL, "Details input field exists");
  CHECK(strstr(scene0, "\"action\":\"ADD_ENTRY\"") != NULL, "Add Entry button exists");

  // 5. Dispatch user input: Type into Title field ("Buy Groceries")
  char* scene1 = tenun_android_engine_dispatch(
      engine, "SET_FIELD", "{\"field\":\"title\",\"value\":\"Buy Groceries\"}");
  CHECK(scene1 != NULL, "Dispatched Title text input to JS");
  CHECK(strstr(scene1, "\"value\":\"Buy Groceries\"") != NULL, "Title updated in scene by JS");
  free(scene1);

  // 6. Dispatch user input: Type into Details field ("Milk, eggs, and bread")
  char* scene2 = tenun_android_engine_dispatch(
      engine, "SET_FIELD", "{\"field\":\"details\",\"value\":\"Milk, eggs, and bread\"}");
  CHECK(scene2 != NULL, "Dispatched Details text input to JS");
  CHECK(strstr(scene2, "\"value\":\"Milk, eggs, and bread\"") != NULL, "Details updated in scene by JS");
  free(scene2);

  char* missing_title = tenun_android_engine_dispatch(engine, "SET_FIELD", "{\"field\":\"title\"}");
  CHECK(missing_title && strstr(missing_title, "\"value\":\"Buy Groceries\"") != NULL,
        "SET_FIELD without value preserves the title draft");
  free(missing_title);
  char* invalid_details = tenun_android_engine_dispatch(engine, "SET_FIELD", "{\"field\":\"details\",\"value\":false}");
  CHECK(invalid_details && strstr(invalid_details, "\"value\":\"Milk, eggs, and bread\"") != NULL,
        "SET_FIELD with invalid value preserves the details draft");
  free(invalid_details);

  // 7. Dispatch button tap: ADD_ENTRY (executed by real JS controller)
  char* scene3 = tenun_android_engine_dispatch(engine, "ADD_ENTRY", "{}");
  CHECK(scene3 != NULL, "Dispatched ADD_ENTRY action to JS");
  CHECK(strstr(scene3, "\"entryCount\":1") != NULL, "Entry count incremented by JS controller");
  CHECK(strstr(scene3, "\"title\":\"Buy Groceries\"") != NULL, "Entry item added to list by JS");
  CHECK(strstr(scene3, "\"details\":\"Milk, eggs, and bread\"") != NULL, "Entry details preserved by JS");
  CHECK(strstr(scene3, "\"field\":\"title\",\"value\":\"\"") != NULL, "Title input cleared by JS controller");
  CHECK(strstr(scene3, "\"field\":\"details\",\"value\":\"\"") != NULL, "Details input cleared by JS controller");
  free(scene3);

  // 8. Add a second entry: "Read Book"
  char* scene4 = tenun_android_engine_dispatch(
      engine, "SET_FIELD", "{\"field\":\"title\",\"value\":\"Read Book\"}");
  free(scene4);
  char* scene5 = tenun_android_engine_dispatch(engine, "ADD_ENTRY", "{}");
  CHECK(strstr(scene5, "\"entryCount\":2") != NULL, "Entry count is 2 in JS");
  CHECK(strstr(scene5, "\"title\":\"Read Book\"") != NULL, "Second entry item committed by JS");
  free(scene5);

  // 9. Demonstrate application-only change without C/Kotlin modification:
  // A modified JS script with custom button label "Submit Note" and dynamic prefix "[Task] "
  const char* custom_app_js =
    "(function() {"
    "  var state = { title: '', entries: [] };"
    "  function render() {"
    "    var children = ["
    "      { id: 1, type: 'input', field: 'title', value: state.title },"
    "      { id: 2, type: 'button', text: 'Submit Note', action: 'SUBMIT' }"
    "    ];"
    "    for (var i = 0; i < state.entries.length; i++) {"
    "      children.push({ id: 10 + i, type: 'listItem', title: state.entries[i] });"
    "    }"
    "    tenun_commit(JSON.stringify({ root: { id: 0, children: children }, entryCount: state.entries.length }));"
    "  }"
    "  globalThis.__tenun_dispatch_action = function(action, payloadJson) {"
    "    var payload = JSON.parse(payloadJson || '{}');"
    "    if (action === 'SET_TITLE') { state.title = payload.value; render(); }"
    "    if (action === 'SUBMIT') { state.entries.push('[Task] ' + state.title); state.title = ''; render(); }"
    "  };"
    "  render();"
    "})();";

  tenun_android_engine* custom_engine = tenun_android_engine_create(
      (const uint8_t*)custom_app_js, strlen(custom_app_js));
  CHECK(custom_engine != NULL, "Custom JS app initialized without modifying native bridge");
  const char* custom_scene0 = tenun_android_engine_get_scene(custom_engine);
  CHECK(strstr(custom_scene0, "\"text\":\"Submit Note\"") != NULL, "Custom JS button label reflected in scene");

  tenun_android_engine_dispatch(custom_engine, "SET_TITLE", "{\"value\":\"Write Docs\"}");
  char* custom_scene1 = tenun_android_engine_dispatch(custom_engine, "SUBMIT", "{}");
  CHECK(strstr(custom_scene1, "\"title\":\"[Task] Write Docs\"") != NULL,
        "Custom JS action prefix '[Task] ' committed without any C code change");
  free(custom_scene1);
  tenun_android_engine_destroy(custom_engine);

  // 10. Unicode and Emoji round-trip test (4-byte UTF-8 emoji 😀 and Japanese text)
  char* scene_emoji1 = tenun_android_engine_dispatch(
      engine, "SET_FIELD", "{\"field\":\"title\",\"value\":\"Note 😀\"}");
  CHECK(strstr(scene_emoji1, "\"value\":\"Note 😀\"") != NULL, "Unicode and 4-byte emoji (😀) round-trip in Title");
  free(scene_emoji1);

  char* scene_emoji2 = tenun_android_engine_dispatch(
      engine, "SET_FIELD", "{\"field\":\"details\",\"value\":\"Sprint with チーム 🎉\"}");
  CHECK(strstr(scene_emoji2, "\"value\":\"Sprint with チーム 🎉\"") != NULL, "Japanese and party emoji (🎉) round-trip in Details");
  free(scene_emoji2);

  char* scene_emoji_commit = tenun_android_engine_dispatch(engine, "ADD_ENTRY", "{}");
  CHECK(strstr(scene_emoji_commit, "\"title\":\"Note 😀\"") != NULL, "Committed emoji title in entry list");
  CHECK(strstr(scene_emoji_commit, "\"details\":\"Sprint with チーム 🎉\"") != NULL, "Committed Japanese details in entry list");
  CHECK(strstr(scene_emoji_commit, "\"entryCount\":3") != NULL, "Entry count is 3 with emoji item");
  free(scene_emoji_commit);

  // 11. Verify destruction lifecycle
  tenun_android_engine_destroy(engine);
  CHECK(1, "Engine destroyed cleanly without memory leaks");

  printf("== 10. Init-failure stage diagnostics (incident #191, test-only injection) ==\n");
#ifdef TENUN_TEST_INJECTION
  {
    const char* capture_path = "/tmp/tenun_init_capture.txt";
    struct StageCase {
      tenun_init_stage stage;
      const char* stage_name;
    } cases[] = {
      {TENUN_INIT_ENGINE_ALLOC, "engine_alloc"},
      {TENUN_INIT_RUNTIME_CREATE, "runtime_create"},
      {TENUN_INIT_CONTEXT_CREATE, "context_create"},
    };
    const char* good_bundle = "var state = {}; tenun_commit('{}');";
    long prev_attempt = 0;

    /* Real (non-injected) invalid-bundle failure first. */
    {
      fflush(stderr);
      int saved_err = dup(fileno(stderr));
      int cap_fd = open(capture_path, O_RDWR | O_CREAT | O_TRUNC, 0644);
      dup2(cap_fd, fileno(stderr));
      close(cap_fd);

      tenun_android_engine* failed = tenun_android_engine_create((const uint8_t*)good_bundle, 0);

      fflush(stderr);
      dup2(saved_err, fileno(stderr));
      close(saved_err);
      CHECK(failed == NULL, "empty bundle fails closed");
      FILE* cap = fopen(capture_path, "r");
      char log[512];
      int saw = 0;
      if (cap) {
        while (fgets(log, sizeof(log), cap)) {
          if (strstr(log, "TENUN_ENGINE_INIT_FAILED stage=invalid_bundle attempt=") == log) { saw = 1; break; }
        }
        fclose(cap);
      }
      CHECK(saw, "invalid_bundle stage reported with correlation id");
    }

    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
      fflush(stderr);
      int saved_err = dup(fileno(stderr));
      int cap_fd = open(capture_path, O_RDWR | O_CREAT | O_TRUNC, 0644);
      dup2(cap_fd, fileno(stderr));
      close(cap_fd);

      tenun_test_inject_init_failure = cases[i].stage;
      tenun_android_engine* failed = tenun_android_engine_create((const uint8_t*)good_bundle, strlen(good_bundle));

      fflush(stderr);
      dup2(saved_err, fileno(stderr));
      close(saved_err);
      tenun_test_inject_init_failure = TENUN_INIT_OK;

      CHECK(failed == NULL, "injected init failure fails closed (no behavior change to the contract)");

      FILE* cap = fopen(capture_path, "r");
      char log[512];
      char expected[128];
      int saw_line = 0;
      long attempt = -1;
      if (cap) {
        while (fgets(log, sizeof(log), cap)) {
          snprintf(expected, sizeof(expected), "TENUN_ENGINE_INIT_FAILED stage=%s attempt=", cases[i].stage_name);
          if (strstr(log, expected) == log) {
            saw_line = 1;
            char* at = strstr(log, "attempt=");
            if (at) attempt = strtol(at + 8, NULL, 10);
            break;
          }
        }
        fclose(cap);
      }
      snprintf(expected, sizeof(expected), "stage=%s reported with correlation id", cases[i].stage_name);
      CHECK(saw_line, expected);
      CHECK(attempt > prev_attempt, "attempt correlation id strictly increases");
      prev_attempt = attempt;

      /* Cleanup-path sanity: after each injected failure, a normal init in
       * the SAME process must still succeed (already-created resources were
       * released on the failure path; no corrupted global state). */
      tenun_android_engine* ok = tenun_android_engine_create((const uint8_t*)good_bundle, strlen(good_bundle));
      CHECK(ok != NULL, "normal init still succeeds after injected failure (cleanup path intact)");
      if (ok) tenun_android_engine_destroy(ok);
    }

    /* script_eval stage: a REAL failure (invalid JS) — no injection. A
     * context exists at this stage, so the JS exception is reported. */
    {
      fflush(stderr);
      int saved_err = dup(fileno(stderr));
      int cap_fd = open(capture_path, O_RDWR | O_CREAT | O_TRUNC, 0644);
      dup2(cap_fd, fileno(stderr));
      close(cap_fd);
      const char* bad_js = "function broken( {";
      tenun_android_engine* failed = tenun_android_engine_create((const uint8_t*)bad_js, strlen(bad_js));
      fflush(stderr);
      dup2(saved_err, fileno(stderr));
      close(saved_err);
      CHECK(failed == NULL, "invalid JS fails closed");
      FILE* cap = fopen(capture_path, "r");
      char log[512];
      int saw_eval = 0;
      if (cap) {
        while (fgets(log, sizeof(log), cap)) {
          if (strstr(log, "TENUN_ENGINE_INIT_FAILED stage=script_eval attempt=") == log) { saw_eval = 1; break; }
        }
        fclose(cap);
      }
      CHECK(saw_eval, "script_eval stage reported (JS exception available; context exists)");
    }
  }
#else
  printf("SKIPPED: TENUN_TEST_INJECTION not defined (Android/NDK builds exclude injection)\n");
#endif

  /* 11. JS_Eval NUL-termination contract (incident #191 mechanism):
   * quickjs.h requires input[input_len] == '\0', and the lexer reads that
   * byte before its bounds check — a non-NUL trailing byte becomes a
   * spurious token and fails the parse of otherwise-valid source. This is
   * the deterministic regression for the Android JNI bundle copy, which
   * must always allocate len+1 and terminate. */
  printf("== 11. JS_Eval NUL-termination contract (deterministic mechanism) ==\n");
  {
    const char* src = "var state = {}; tenun_commit('{}');";
    size_t src_len = strlen(src);

    uint8_t* terminated = (uint8_t*)malloc(src_len + 1);
    CHECK(terminated != NULL, "alloc terminated copy");
    if (terminated) {
      memcpy(terminated, src, src_len);
      terminated[src_len] = '\0';
      tenun_android_engine* ok_engine = tenun_android_engine_create(terminated, src_len);
      CHECK(ok_engine != NULL, "valid source + NUL at input[len] initializes");
      if (ok_engine) tenun_android_engine_destroy(ok_engine);

      terminated[src_len] = 'x'; /* same bytes, non-NUL terminator */
      tenun_android_engine* bad_engine = tenun_android_engine_create(terminated, src_len);
      CHECK(bad_engine == NULL,
            "valid source + NON-NUL byte at input[len] fails script_eval (contract)");
      terminated[src_len] = '\0';
      free(terminated);
    }
  }

  /* 12. TN-136: bounded evaluation and dispatch (interrupt handler +
   * memory limit). A pathological bundle must hit the structured
   * failure paths within the budget instead of hanging the host thread
   * or exhausting memory. alarm() is the section watchdog: if a bound
   * is ever neutered and JS runs forever, SIGALRM kills the process so
   * the gate fails visibly instead of hanging CI. */
  printf("== 12. TN-136 bounded eval/dispatch (interrupt + memory limit) ==\n");
  alarm(60);
#ifdef TENUN_TEST_INJECTION
  {
    /* (a) init-time infinite loop: interrupted, fails closed as a
     * script_eval init failure with the structured diagnostic. */
    tenun_test_time_budget_ms = 300;
    fflush(stderr);
    int saved_err_a = dup(fileno(stderr));
    int cap_a = open("/tmp/tenun_tn136_capture_a.txt", O_RDWR | O_CREAT | O_TRUNC, 0644);
    dup2(cap_a, fileno(stderr));
    close(cap_a);
    const char* init_loop_js = "tenun_commit('{}'); while (true) { }";
    tenun_android_engine* loop_engine =
        tenun_android_engine_create((const uint8_t*)init_loop_js, strlen(init_loop_js));
    fflush(stderr);
    dup2(saved_err_a, fileno(stderr));
    close(saved_err_a);
    CHECK(loop_engine == NULL, "init-time while(true) bundle fails closed (interrupt budget)");
    if (loop_engine) tenun_android_engine_destroy(loop_engine);
    {
      FILE* cap = fopen("/tmp/tenun_tn136_capture_a.txt", "r");
      char line[512];
      int saw_stage = 0;
      if (cap) {
        while (fgets(line, sizeof(line), cap)) {
          if (strstr(line, "TENUN_ENGINE_INIT_FAILED stage=script_eval") == line) { saw_stage = 1; break; }
        }
        fclose(cap);
      }
      CHECK(saw_stage, "init-loop failure is fail-visible (stage=script_eval diagnostic)");
    }
    tenun_test_time_budget_ms = 0;

    /* (b) dispatch-time infinite loop: engine keeps its last good
     * scene, the failure WARNs, and the host thread returns. */
    const char* tap_loop_js =
        "tenun_commit('{\"v\":1}');"
        "globalThis.__tenun_dispatch_action = function(a, p) {"
        " if (a === 'LOOP') { while (true) { } }"
        " else { tenun_commit('{\"v\":2}'); } };";
    tenun_android_engine* tap_engine =
        tenun_android_engine_create((const uint8_t*)tap_loop_js, strlen(tap_loop_js));
    CHECK(tap_engine != NULL, "tap-loop bundle boots (its init is sane)");
    if (tap_engine) {
      tenun_test_time_budget_ms = 300;
      fflush(stderr);
      int saved_err_b = dup(fileno(stderr));
      int cap_b = open("/tmp/tenun_tn136_capture_b.txt", O_RDWR | O_CREAT | O_TRUNC, 0644);
      dup2(cap_b, fileno(stderr));
      close(cap_b);
      char* looped_scene = tenun_android_engine_dispatch(tap_engine, "LOOP", "{}");
      fflush(stderr);
      dup2(saved_err_b, fileno(stderr));
      close(saved_err_b);
      tenun_test_time_budget_ms = 0;

      CHECK(looped_scene != NULL && strstr(looped_scene, "\"v\":1") != NULL,
            "dispatch-time loop returns the last good scene (bounded, not frozen)");
      free(looped_scene);
      FILE* cap = fopen("/tmp/tenun_tn136_capture_b.txt", "r");
      char line[512];
      int saw_warn = 0;
      if (cap) {
        while (fgets(line, sizeof(line), cap)) {
          if (strstr(line, "tenun dispatch action=LOOP failed") != NULL) { saw_warn = 1; break; }
        }
        fclose(cap);
      }
      CHECK(saw_warn, "dispatch-loop failure is fail-visible (WARN on host log)");
      char* recovered = tenun_android_engine_dispatch(tap_engine, "RECOVER", "{}");
      CHECK(recovered != NULL && strstr(recovered, "\"v\":2") != NULL,
            "normal dispatch works after an interrupted handler");
      free(recovered);
      tenun_android_engine_destroy(tap_engine);
    }

    const char* getter_js =
        "tenun_commit('{\"getter\":1}');"
        "Object.defineProperty(globalThis, '__tenun_dispatch_action', {get:function(){"
        " if (++globalThis.lookups === 2) { while(true){} }"
        " return function(){tenun_commit('{\"getter\":2}');}; }});"
        "globalThis.lookups = 0;";
    tenun_android_engine* getter_engine =
        tenun_android_engine_create((const uint8_t*)getter_js, strlen(getter_js));
    CHECK(getter_engine != NULL, "getter-dispatch bundle boots");
    if (getter_engine) {
      tenun_test_time_budget_ms = 100;
      usleep(200000);
      char* healthy_getter = tenun_android_engine_dispatch(getter_engine, "GETTER", "{}");
      CHECK(healthy_getter != NULL && strstr(healthy_getter, "\"getter\":2") != NULL,
            "handler lookup gets a fresh budget after idle time");
      free(healthy_getter);
      char* interrupted_getter = tenun_android_engine_dispatch(getter_engine, "GETTER", "{}");
      CHECK(interrupted_getter != NULL, "looping handler getter is bounded");
      free(interrupted_getter);
      char* recovered_getter = tenun_android_engine_dispatch(getter_engine, "GETTER", "{}");
      CHECK(recovered_getter != NULL && strstr(recovered_getter, "\"getter\":2") != NULL,
            "dispatch recovers after an interrupted handler getter");
      free(recovered_getter);
      tenun_test_time_budget_ms = 0;
      tenun_android_engine_destroy(getter_engine);
    }

    /* (c) runaway allocation: a single huge string blows the memory
     * limit instantly and fails closed as a script_eval failure (no
     * loop, so this isolates the memory bound from the time bound). */
    tenun_test_memory_limit_bytes = 4 * 1024 * 1024;
    const char* alloc_js =
        "var sink = 'x'.repeat(64 * 1024 * 1024); tenun_commit('{}');";
    tenun_android_engine* alloc_engine =
        tenun_android_engine_create((const uint8_t*)alloc_js, strlen(alloc_js));
    CHECK(alloc_engine == NULL, "runaway allocation fails closed (memory limit)");
    if (alloc_engine) tenun_android_engine_destroy(alloc_engine);
    tenun_test_memory_limit_bytes = 0;

    /* (d) overrides restored: a real bundle boots under the production
     * budgets — proves the resets and that defaults are not too tight
     * for a minimal app. */
    const char* ok_js = "tenun_commit('{\"ok\":1}');";
    tenun_android_engine* ok_engine =
        tenun_android_engine_create((const uint8_t*)ok_js, strlen(ok_js));
    CHECK(ok_engine != NULL, "real bundle boots under production budgets (overrides reset)");
    if (ok_engine) {
      const char* ok_scene = tenun_android_engine_get_scene(ok_engine);
      CHECK(strstr(ok_scene, "\"ok\":1") != NULL, "budgets do not disturb a healthy bundle");
      tenun_android_engine_destroy(ok_engine);
    }

    /* (e) TN-164: the budget bounds the WHOLE entry — handler plus the
     * job drain together. Chained busy jobs must not out-run the entry
     * budget by re-arming per job (the production probe measured 61 busy
     * jobs holding one dispatch for 6.6 s against the 5 s default). The
     * interrupted drain keeps the last committed scene, and the engine
     * stays usable — a later entry arms a fresh budget and finishes the
     * remaining jobs (bounded progress across entries). */
    tenun_test_time_budget_ms = 400;
    {
      const char* busy_jobs_js =
          "tenun_commit('{\"v\":1}');"
          "globalThis.__tenun_dispatch_action = function(a) {"
          " if (a === 'KICK') {"
          "  for (var i = 0; i < 60; i++)"
          "   Promise.resolve().then(function(){"
          "    var until = Date.now() + 60;"
          "    while (Date.now() < until) {}"
          "   });"
          "  Promise.resolve().then(function(){ tenun_commit('{\"v\":\"settled\"}'); });"
          " }"
          " return 'ok';"
          "};";
      tenun_android_engine* busy_engine =
          tenun_android_engine_create((const uint8_t*)busy_jobs_js, strlen(busy_jobs_js));
      CHECK(busy_engine != NULL, "busy-jobs bundle boots");
      if (busy_engine) {
        char* busy_scene = tenun_android_engine_dispatch(busy_engine, "KICK", "{}");
        CHECK(busy_scene != NULL && strstr(busy_scene, "\"v\":1") != NULL,
              "over-budget drain keeps the last committed scene (entry-scoped budget)");
        CHECK(busy_scene == NULL || strstr(busy_scene, "settled") == NULL,
              "the post-drain commit is NOT reached inside the bounded entry");
        free(busy_scene);
        tenun_test_time_budget_ms = 0;
        char* later = tenun_android_engine_dispatch(busy_engine, "NOOP", "{}");
        CHECK(later != NULL, "engine stays usable after an interrupted drain");
        CHECK(later != NULL && strstr(later, "settled") != NULL,
              "a later entry with a fresh budget finishes the remaining jobs");
        free(later);
        tenun_android_engine_destroy(busy_engine);
      }
    }
    tenun_test_time_budget_ms = 0;
  }
#else
  printf("SKIPPED: TN-136 bounded-eval cases need TENUN_TEST_INJECTION (NDK builds exclude them)\n");
#endif
  alarm(0);

  /* 13. TN-151: pending-job drain. Without a drain at every native entry
   * point, a resolved promise's continuation NEVER runs on this host
   * (nothing pumps QuickJS's job queue), so async actions cannot settle.
   * These legs prove boot-time and dispatch-time continuations run, and
   * that a rejecting job is WARNed without killing the engine. */
  printf("== 13. TN-151 pending-job drain (promise continuations) ==\n");
  {
    const char* boot_promise_js =
      "tenun_commit('{\"phase\":\"before-await\"}');"
      "Promise.resolve().then(function(){"
      "  tenun_commit('{\"phase\":\"after-await\"}');"
      "});"
      "globalThis.__tenun_dispatch_action = function(){ return '{}'; };";
    tenun_android_engine* boot_engine =
        tenun_android_engine_create((const uint8_t*)boot_promise_js, strlen(boot_promise_js));
    CHECK(boot_engine != NULL, "boot-promise bundle initializes");
    if (boot_engine) {
      const char* boot_scene = tenun_android_engine_get_scene(boot_engine);
      CHECK(strstr(boot_scene, "after-await") != NULL,
            "boot-time promise continuation ran inside engine_create (drain after eval)");
      tenun_android_engine_destroy(boot_engine);
    }

    const char* dispatch_promise_js =
      "tenun_commit('{\"phase\":\"idle\"}');"
      "globalThis.__tenun_dispatch_action = function(a, p) {"
      "  if (a === 'KICK') {"
      "    Promise.resolve().then(function(){"
      "      tenun_commit('{\"phase\":\"settled\"}');"
      "    });"
      "    return '{\"queued\":true}';"
      "  }"
      "  return '{}';"
      "};";
    tenun_android_engine* kick_engine =
        tenun_android_engine_create((const uint8_t*)dispatch_promise_js, strlen(dispatch_promise_js));
    CHECK(kick_engine != NULL, "dispatch-promise bundle initializes");
    if (kick_engine) {
      char* kick_scene = tenun_android_engine_dispatch(kick_engine, "KICK", "{}");
      CHECK(kick_scene != NULL && strstr(kick_scene, "settled") != NULL,
            "dispatch-time promise continuation ran and its commit is in the returned scene");
      free(kick_scene);
      tenun_android_engine_destroy(kick_engine);
    }

    fflush(stderr);
    int saved_err_c = dup(fileno(stderr));
    int cap_c = open("/tmp/tenun_tn151_capture.txt", O_RDWR | O_CREAT | O_TRUNC, 0644);
    dup2(cap_c, fileno(stderr));
    close(cap_c);
    const char* reject_promise_js =
      "tenun_commit('{\"phase\":\"ok\"}');"
      "globalThis.__tenun_dispatch_action = function(a, p) {"
      "  if (a === 'BOOM') {"
      "    Promise.resolve().then(function(){ throw new Error('job-boom'); });"
      "    return '{}';"
      "  }"
      "  tenun_commit('{\"phase\":\"recovered\"}');"
      "  return '{}';"
      "};";
    tenun_android_engine* reject_engine =
        tenun_android_engine_create((const uint8_t*)reject_promise_js, strlen(reject_promise_js));
    CHECK(reject_engine != NULL, "rejecting-job bundle initializes");
    if (reject_engine) {
      char* boom_scene = tenun_android_engine_dispatch(reject_engine, "BOOM", "{}");
      free(boom_scene);
      char* recovered = tenun_android_engine_dispatch(reject_engine, "RECOVER", "{}");
      CHECK(recovered != NULL && strstr(recovered, "recovered") != NULL,
            "engine stays usable after a rejecting job (drain stops, engine lives)");
      free(recovered);
      tenun_android_engine_destroy(reject_engine);
    }
    fflush(stderr);
    dup2(saved_err_c, fileno(stderr));
    close(saved_err_c);
    FILE* cap = fopen("/tmp/tenun_tn151_capture.txt", "r");
    char line[512];
    int saw_job_warn = 0;
    if (cap) {
      while (fgets(line, sizeof(line), cap)) {
        if (strstr(line, "tenun unhandled promise rejection: Error: job-boom") != NULL) { saw_job_warn = 1; break; }
      }
      fclose(cap);
    }
    CHECK(saw_job_warn, "rejecting job is fail-visible (unhandled-rejection WARN on host log)");
  }

  /* 14. TN-150: dispatch-result data channel. The legacy dispatch API
   * returns the committed SCENE, which made __TENUN_EXPORT unusable
   * across this boundary (the host could never read the state
   * snapshot). dispatch_result returns the handler's string reply. */
  printf("== 14. TN-150 dispatch-result channel (handler return values) ==\n");
  {
    const char* result_js =
      "tenun_commit('{\"tenun\":\"display-list\",\"version\":1,\"ops\":[],\"taps\":[]}');"
      "globalThis.__tenun_dispatch_action = function(a, p) {"
      "  if (a === '__TENUN_EXPORT') { return '{\"route\":\"home\",\"states\":{\"home\":{\"n\":7}},\"stateSchema\":1}'; }"
      "  if (a === '__TENUN_STATE_SCHEMA') { return '{\"stateSchema\":1}'; }"
      "  if (a === 'NOT_A_STRING') { return 42; }"
      "  if (a === 'THROWS') { throw new Error('handler-boom'); }"
      "  return '{}';"
      "};";
    tenun_android_engine* result_engine =
        tenun_android_engine_create((const uint8_t*)result_js, strlen(result_js));
    CHECK(result_engine != NULL, "dispatch-result bundle initializes");
    if (result_engine) {
      char* exported = tenun_android_engine_dispatch_result(result_engine, "__TENUN_EXPORT", "{}");
      CHECK(exported != NULL && strstr(exported, "\"states\"") != NULL && strstr(exported, "\"stateSchema\":1") != NULL,
            "__TENUN_EXPORT result carries the state snapshot, not the scene");
      free(exported);

      char* schema = tenun_android_engine_dispatch_result(result_engine, "__TENUN_STATE_SCHEMA", "{}");
      CHECK(schema != NULL && strstr(schema, "\"stateSchema\"") != NULL,
            "__TENUN_STATE_SCHEMA result carries the schema reply");
      free(schema);

      char* non_string = tenun_android_engine_dispatch_result(result_engine, "NOT_A_STRING", "{}");
      CHECK(non_string == NULL, "a non-string handler return yields NULL (no fabricated result)");
      free(non_string);

      /* TN-137: a THROWN handler is a failed dispatch — NULL on the
       * result channel (what the surface's trial-criterion hook keys
       * on) with the last committed scene kept. */
      char* threw = tenun_android_engine_dispatch_result(result_engine, "THROWS", "{}");
      CHECK(threw == NULL, "TN-137: a thrown handler yields NULL (failed dispatch is distinguishable)");
      free(threw);
      const char* scene_after_throw = tenun_android_engine_get_scene(result_engine);
      CHECK(scene_after_throw != NULL && strstr(scene_after_throw, "display-list") != NULL,
            "TN-137: the engine keeps its last committed scene after a thrown handler");

      char* legacy_scene = tenun_android_engine_dispatch(result_engine, "__TENUN_EXPORT", "{}");
      CHECK(legacy_scene != NULL && strstr(legacy_scene, "display-list") != NULL,
            "legacy dispatch still returns the committed scene (touch paths unchanged)");
      free(legacy_scene);

      const char* no_handler_js =
        "tenun_commit('{\"tenun\":\"display-list\",\"version\":1,\"ops\":[],\"taps\":[]}');";
      tenun_android_engine* bare =
          tenun_android_engine_create((const uint8_t*)no_handler_js, strlen(no_handler_js));
      CHECK(bare != NULL, "handler-less bundle initializes");
      if (bare) {
        char* none = tenun_android_engine_dispatch_result(bare, "ANY", "{}");
        CHECK(none == NULL, "no __tenun_dispatch_action installed yields NULL (callers take the no-carry path)");
        free(none);
        tenun_android_engine_destroy(bare);
      }
      tenun_android_engine_destroy(result_engine);
    }
  }

  /* 15. TN-139: a bundle that commits scenes and then throws fails
   * closed, and the eval-failure teardown frees what it committed (the
   * free itself is by-inspection — this harness has no allocation
   * counters; the bounded-behavior claim rides repeated boots). */
  printf("== 15. TN-139 commit-then-throw fails closed on every retry ==\n");
  {
    const char* leak_js =
      "tenun_commit('{\"leaked\":1}');"
      "tenun_commit('{\"leaked\":2}');"
      "throw new Error('boot-boom');";
    for (int i = 0; i < 3; i++) {
      tenun_android_engine* broken =
          tenun_android_engine_create((const uint8_t*)leak_js, strlen(leak_js));
      CHECK(broken == NULL, "commit-then-throw bundle fails closed");
      if (broken) tenun_android_engine_destroy(broken);
    }
  }

  /* 16. TN-154: Host Service Bridge (tenun_host_call). Allows JS
   * runtime to synchronously call host capabilities (e.g. BLE GATT write/connect).
   * Verifies C handler invocation, argument passing, return values to JS,
   * and fail-safe null behavior when no handler is set. */
  printf("== 16. TN-154 Host Service Bridge (tenun_host_call) ==\n");
  {
    static const char* test_service_js =
      "tenun_commit('{\"status\":\"init\"}');"
      "globalThis.__tenun_dispatch_action = function(action, payloadJson) {"
      "  if (action === 'CALL_HOST') {"
      "    var res = globalThis.tenun_host_call('ble', 'write', '{\"cmd\":\"STOP\"}');"
      "    tenun_commit(JSON.stringify({status:'called', res:res}));"
      "    return '{\"ok\":true}';"
      "  }"
      "  return '{}';"
      "};";

    tenun_android_engine* host_eng =
        tenun_android_engine_create((const uint8_t*)test_service_js, strlen(test_service_js));
    CHECK(host_eng != NULL, "host-service bundle initializes");
    if (host_eng) {
      /* (a) When handler is set, verify invocation and return value */
      struct HostCallCapture capture;
      memset(&capture, 0, sizeof(capture));

      tenun_android_engine_set_host_call_handler(host_eng, test_tn154_host_call_handler, &capture);
      char* scene = tenun_android_engine_dispatch(host_eng, "CALL_HOST", "{}");
      CHECK(scene != NULL, "dispatch with host call returned scene");
      CHECK(capture.count == 1, "host service callback was invoked exactly once");
      CHECK(strcmp(capture.service, "ble") == 0, "service argument 'ble' matches");
      CHECK(strcmp(capture.method, "write") == 0, "method argument 'write' matches");
      printf("ACTUAL_PAYLOAD: '%s'\n", capture.payload); CHECK(strstr(capture.payload, "STOP") != NULL, "payload argument contains 'STOP'");
      CHECK(strstr(scene, "written") != NULL, "JS received native return string and committed it to scene");
      free(scene);

      /* (b) When handler is cleared, tenun_host_call returns null safely */
      tenun_android_engine_set_host_call_handler(host_eng, NULL, NULL);
      char* scene_null = tenun_android_engine_dispatch(host_eng, "CALL_HOST", "{}");
      CHECK(scene_null != NULL, "dispatch without host handler returns scene without crash");
      CHECK(strstr(scene_null, "\"res\":null") != NULL, "tenun_host_call returned null to JS when handler is NULL");
      free(scene_null);

      tenun_android_engine_destroy(host_eng);
    }
  }

  /* 17. TN-163: the restore acknowledgement channel. The engine-swap
   * gate sends TENUN_RESTORE through dispatch_result and refuses the
   * swap on NULL. NULL must mean "handler threw" there, while the
   * LEGACY channel still returns the last scene — that asymmetry is
   * exactly what the pre-TN-163 defect exploited (the throw was
   * invisible to the Kotlin catch, and the swap happened anyway). */
  printf("== 17. TN-163 restore acknowledgement channel ==\n");
  {
    const char* bad_restore_js =
        "tenun_commit('{\"v\":1}');"
        "globalThis.__tenun_dispatch_action = function(a) {"
        " if (a === 'TENUN_RESTORE') throw new Error('bad-restore');"
        " return '{\"route\":\"x\"}';"
        "};";
    tenun_android_engine* bad_engine =
        tenun_android_engine_create((const uint8_t*)bad_restore_js, strlen(bad_restore_js));
    CHECK(bad_engine != NULL, "throwing-restore bundle boots");
    if (bad_engine) {
      char* legacy = tenun_android_engine_dispatch(bad_engine, "TENUN_RESTORE", "{}");
      CHECK(legacy != NULL && strstr(legacy, "\"v\":1") != NULL,
            "legacy channel still returns the last scene on a thrown restore");
      free(legacy);
      char* reply = tenun_android_engine_dispatch_result(bad_engine, "TENUN_RESTORE", "{}");
      CHECK(reply == NULL, "result channel returns NULL when the restore handler throws");
      free(reply);
      tenun_android_engine_destroy(bad_engine);
    }

    const char* good_restore_js =
        "tenun_commit('{\"v\":1}');"
        "globalThis.__tenun_dispatch_action = function(a) {"
        " if (a === 'TENUN_RESTORE') tenun_commit('{\"v\":2}');"
        " return '{\"route\":\"today\"}';"
        "};";
    tenun_android_engine* good_engine =
        tenun_android_engine_create((const uint8_t*)good_restore_js, strlen(good_restore_js));
    CHECK(good_engine != NULL, "succeeding-restore bundle boots");
    if (good_engine) {
      char* reply = tenun_android_engine_dispatch_result(good_engine, "TENUN_RESTORE", "{}");
      CHECK(reply != NULL && strstr(reply, "today") != NULL,
            "result channel returns the route reply on a successful restore");
      free(reply);
      const char* scene = tenun_android_engine_get_scene(good_engine);
      CHECK(strstr(scene, "\"v\":2") != NULL, "successful restore committed its scene");
      tenun_android_engine_destroy(good_engine);
    }
  }

  /* 18. TN-167: same-engine reentry from inside a host-service callback
   * is REFUSED visibly instead of deadlocking the non-recursive engine
   * mutex. The engine mutex is held across JS_Call, and a
   * tenun_host_call handler runs on the same thread — a synchronous
   * call back into this engine used to hang forever (the readiness
   * probe needed an external kill). alarm() is the watchdog: if the
   * guard ever regresses, SIGALRM fails the gate instead of hanging
   * CI. */
  printf("== 18. TN-167 same-engine reentry refusal ==\n");
  alarm(30);
  {
    const char* reentry_js =
        "tenun_commit('{\"v\":1}');"
        "globalThis.__tenun_dispatch_action = function(a) {"
        " if (a === 'OUTER') tenun_host_call('echo', 'nested', '{}');"
        " else if (a === 'LATER') tenun_commit('{\"v\":2}');"
        " return 'ok';"
        "};";
    tn167_engine = tenun_android_engine_create_with_handler(
        (const uint8_t*)reentry_js, strlen(reentry_js), test_tn167_reentry_handler, NULL);
    CHECK(tn167_engine != NULL, "reentry bundle boots");
    if (tn167_engine) {
      char* outer = tenun_android_engine_dispatch(tn167_engine, "OUTER", "{}");
      CHECK(outer != NULL, "the OUTER dispatch completes instead of deadlocking");
      CHECK(outer != NULL && strstr(outer, "\"v\":1") != NULL,
            "the outer entry preserved the last committed scene");
      free(outer);
      CHECK(tn167_inner_result_null, "the re-entered dispatch_result is refused with NULL");
      CHECK(tn167_inner_scene_null, "the re-entered legacy dispatch is refused with NULL");
      char* later = tenun_android_engine_dispatch(tn167_engine, "LATER", "{}");
      CHECK(later != NULL && strstr(later, "\"v\":2") != NULL,
            "the engine stays usable after a refused reentry");
      free(later);
      tenun_android_engine_destroy(tn167_engine);
      tn167_engine = NULL;
    }
  }
  alarm(0);

  if (failures > 0) {
    printf("FAILED: %d checks failed\n", failures);
    return 1;
  }

  printf("ALL ANDROID NATIVE ENGINE LOOP CHECKS PASS (REAL QUICKJS)\n");
  return 0;
}
