package ws

import "testing"

func TestConnectionIDsAreUniqueAcrossServers(t *testing.T) {
	seen := make(map[string]bool)
	for range 2 {
		s, err := New(Config{JWTSecret: t.Name()}, nil)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			if err := s.Close(); err != nil {
				t.Errorf("close server: %v", err)
			}
		})
		for range 2 {
			id := s.nextConnectionID()
			if id == "" || seen[id] {
				t.Fatalf("empty or duplicate sender ID %q", id)
			}
			seen[id] = true
		}
	}
}
