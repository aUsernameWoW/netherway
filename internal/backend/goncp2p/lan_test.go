package goncp2p

import "testing"

// The LAN path itself (gonc's multicast discovery) cannot be exercised in
// a unit test: discovery deliberately does not pair two endpoints on the
// same host, so a single CI machine never sees it succeed. It is verified
// across two hosts instead (see the PR for #36); these tests pin the
// pieces that decide whether and how it runs.

func TestLANTransport(t *testing.T) {
	for _, tc := range []struct {
		network, pref string
		ok            bool
	}{
		{"any", "", true}, {"tcp", "", true}, {"tcp4", "", true},
		{"udp", "udp", true}, {"udp4", "udp", true},
		{"tcp6", "", false}, {"udp6", "", false},
	} {
		pref, ok := lanTransport(tc.network)
		if pref != tc.pref || ok != tc.ok {
			t.Errorf("lanTransport(%q) = %q, %v; want %q, %v", tc.network, pref, ok, tc.pref, tc.ok)
		}
	}
}

func TestNextLANDelay(t *testing.T) {
	d := lanRetryDelay
	for i := 0; i < 20; i++ {
		d = nextLANDelay(d)
	}
	if d != lanRetryMax {
		t.Fatalf("backoff did not settle at the cap: %v", d)
	}
	if got := nextLANDelay(lanRetryDelay); got != 2*lanRetryDelay {
		t.Fatalf("nextLANDelay(%v) = %v", lanRetryDelay, got)
	}
}
