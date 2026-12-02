package main

import "testing"

func TestParsePositiveInt(t *testing.T) {
	cases := []struct {
		value   string
		want    int
		wantErr bool
	}{
		{value: "16", want: 16},
		{value: "1", want: 1},
		{value: "0", wantErr: true},
		{value: "-3", wantErr: true},
		{value: "abc", wantErr: true},
		{value: "", wantErr: true},
		{value: "2.5", wantErr: true},
	}
	for _, tc := range cases {
		got, err := parsePositiveInt(tc.value)
		if tc.wantErr {
			if err == nil {
				t.Fatalf("parsePositiveInt(%q): expected error, got %d", tc.value, got)
			}
			continue
		}
		if err != nil {
			t.Fatalf("parsePositiveInt(%q): unexpected error: %v", tc.value, err)
		}
		if got != tc.want {
			t.Fatalf("parsePositiveInt(%q) = %d, want %d", tc.value, got, tc.want)
		}
	}
}
