package weather

import "testing"

func TestGridKeySeparatesRegions(t *testing.T) {
	for _, region := range []string{RegionCN, RegionGlobal} {
		key, lat, lng := gridKey(-0.009, 121.479, region)
		if key != "weather:"+region+":0.00:121.47" || lat != 0 || lng != 121.47 {
			t.Errorf("grid for %s = %q (%v, %v)", region, key, lat, lng)
		}
	}
}
