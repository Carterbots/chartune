package geo

import "testing"

// Pure-function validation tests for Echo registration and walk-event
// ingestion. No database is touched.

const testSceneID = "123e4567-e89b-12d3-a456-426614174000"

func TestValidateEchoObjectKeyOwnership(t *testing.T) {
	valid := "echoes/" + testSceneID + "/user-1/0123456789abcdef.ogg"
	if err := ValidateEchoObjectKey(valid, testSceneID, "user-1"); err != nil {
		t.Fatalf("valid key rejected: %v", err)
	}
	validWav := "echoes/" + testSceneID + "/user-1/clip_2.wav"
	if err := ValidateEchoObjectKey(validWav, testSceneID, "user-1"); err != nil {
		t.Fatalf("valid wav key rejected: %v", err)
	}
	cases := map[string]string{
		"other user":   "echoes/" + testSceneID + "/user-2/abc.ogg",
		"other scene":  "echoes/123e4567-e89b-12d3-a456-426614174001/user-1/abc.ogg",
		"nested file":  "echoes/" + testSceneID + "/user-1/sub/abc.ogg",
		"bad ext":      "echoes/" + testSceneID + "/user-1/abc.mp3",
		"no file":      "echoes/" + testSceneID + "/user-1/",
		"traversal":    "echoes/" + testSceneID + "/user-1/../abc.ogg",
		"absolute":     "/echoes/" + testSceneID + "/user-1/abc.ogg",
		"wrong prefix": "scenes/" + testSceneID + "/user-1/abc.ogg",
	}
	for name, key := range cases {
		if err := ValidateEchoObjectKey(key, testSceneID, "user-1"); err == nil {
			t.Errorf("%s: key %q accepted, want error", name, key)
		}
	}
	if _, err := EchoObjectKeyPrefix(testSceneID, "user/with/slash"); err == nil {
		t.Error("user id with slash accepted as key segment")
	}
	if _, err := EchoObjectKeyPrefix("not-a-uuid", "user-1"); err == nil {
		t.Error("non-UUID scene id accepted")
	}
}

func TestValidateEchoDurationAndVisibility(t *testing.T) {
	for _, ms := range []int64{3000, 5000, 10000} {
		if err := ValidateEchoDurationMs(ms); err != nil {
			t.Errorf("duration %d rejected: %v", ms, err)
		}
	}
	for _, ms := range []int64{0, 2999, 10001, -1} {
		if err := ValidateEchoDurationMs(ms); err == nil {
			t.Errorf("duration %d accepted, want error", ms)
		}
	}
	if err := ValidateEchoVisibility("public"); err != nil {
		t.Errorf("public rejected: %v", err)
	}
	if err := ValidateEchoVisibility("private"); err != nil {
		t.Errorf("private rejected: %v", err)
	}
	if err := ValidateEchoVisibility("friends"); err == nil {
		t.Error("friends visibility accepted, want error")
	}
	if got := InitialModerationStatus("public"); got != "pending" {
		t.Errorf("public initial status = %q, want pending", got)
	}
	if got := InitialModerationStatus("private"); got != "approved" {
		t.Errorf("private initial status = %q, want approved", got)
	}
}

func TestValidateEchoExtension(t *testing.T) {
	for input, want := range map[string]string{
		"ogg": "ogg", ".ogg": "ogg", "OGG": "ogg", "wav": "wav", ".WAV": "wav",
	} {
		got, err := ValidateEchoExtension(input)
		if err != nil || got != want {
			t.Errorf("extension %q = %q, %v; want %q", input, got, err, want)
		}
	}
	for _, input := range []string{"mp3", "", "ogg/wav"} {
		if _, err := ValidateEchoExtension(input); err == nil {
			t.Errorf("extension %q accepted, want error", input)
		}
	}
}

func TestValidateWalkEvent(t *testing.T) {
	nowMs := int64(1800000000000)
	lat, lng := 30.2431, 120.1412
	weather := 3
	valid := []WalkEventInput{
		{EventType: "dwell", NodeID: "n_bridge", DwellMs: 45000, Lat: &lat, Lng: &lng},
		{EventType: "branch_choice", NodeID: "n_fork", ChoiceID: "left"},
		{EventType: "weather_trigger", WeatherCode: &weather},
		{EventType: "node_enter", NodeID: "n_west_gate"},
	}
	for i, event := range valid {
		if err := ValidateWalkEvent(event, nowMs); err != nil {
			t.Errorf("valid event %d rejected: %v", i, err)
		}
	}
	badLat := 91.0
	invalid := []WalkEventInput{
		{EventType: "teleport"},
		{EventType: "branch_choice", NodeID: "n_fork"},          // missing choice_id
		{EventType: "weather_trigger"},                          // missing weather_code
		{EventType: "dwell", Lat: &lat},                         // lng missing
		{EventType: "dwell", Lng: &lng},                         // lat missing
		{EventType: "dwell", Lat: &badLat, Lng: &lng},           // lat out of range
		{EventType: "dwell", DwellMs: -1},                       // negative dwell
		{EventType: "node_enter", OccurredAtMs: ptrInt64(nowMs + 3600000)}, // future
	}
	for i, event := range invalid {
		if err := ValidateWalkEvent(event, nowMs); err == nil {
			t.Errorf("invalid event %d accepted, want error", i)
		}
	}
}

func TestValidateWalkEventBatchBounds(t *testing.T) {
	nowMs := int64(1800000000000)
	if err := ValidateWalkEventBatch(nil, nowMs); err == nil {
		t.Error("empty batch accepted")
	}
	batch := make([]WalkEventInput, MaxWalkEventsPerBatch+1)
	for i := range batch {
		batch[i] = WalkEventInput{EventType: "node_enter"}
	}
	if err := ValidateWalkEventBatch(batch, nowMs); err == nil {
		t.Error("oversized batch accepted")
	}
	if err := ValidateWalkEventBatch(batch[:MaxWalkEventsPerBatch], nowMs); err != nil {
		t.Errorf("max-size batch rejected: %v", err)
	}
}

func TestValidateTimestampWindowAndRate(t *testing.T) {
	nowMs := int64(1800000000000)
	if err := ValidateTimestampMs(nowMs, nowMs); err != nil {
		t.Errorf("now rejected: %v", err)
	}
	if err := ValidateTimestampMs(0, nowMs); err == nil {
		t.Error("zero timestamp accepted")
	}
	if err := ValidateTimestampMs(nowMs+10*60*1000, nowMs); err == nil {
		t.Error("far-future timestamp accepted")
	}
	if err := ValidateAnalyticsWindow(nowMs, nowMs); err == nil {
		t.Error("empty analytics window accepted")
	}
	if err := ValidateAnalyticsWindow(nowMs-MaxAnalyticsWindowMs-1, nowMs); err == nil {
		t.Error("oversized analytics window accepted")
	}
	if got := Rate(3, 4); got != 0.75 {
		t.Errorf("Rate(3,4) = %v, want 0.75", got)
	}
	if got := Rate(0, 0); got != 0 {
		t.Errorf("Rate(0,0) = %v, want 0 (empty dashboard)", got)
	}
	if got := ClampLimit(0, 20, 100); got != 20 {
		t.Errorf("ClampLimit default = %d, want 20", got)
	}
	if got := ClampLimit(10000, 20, 100); got != 100 {
		t.Errorf("ClampLimit max = %d, want 100", got)
	}
}

func ptrInt64(v int64) *int64 { return &v }
