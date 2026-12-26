package output

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"

	"encoding/json/jsontext"

	"github.com/Fukuemon/depwalk/core/internal/graph"
)

func at(path string, line int) *graph.SourceLocation {
	return &graph.SourceLocation{Path: path, StartLine: line}
}

func unsortedOmissions() []Omission {
	return []Omission{
		{Kind: "declaration", Message: "d", Location: at("src/B.java", 3)},
		{Kind: "call", Message: "c2", Location: at("src/B.java", 3)},
		{Kind: "call", Message: "c1", RelatedMethodID: "java:A#run()", Location: at("src/A.java", 12)},
	}
}

func TestJSONOmissionsGolden(t *testing.T) {
	view := jsonNoReachView()
	view.Omissions = sortedOmissions(unsortedOmissions())

	assertGolden(t, FormatJSON, view, "json-omissions.json")
}

func TestConsoleOmissionsGolden(t *testing.T) {
	calls := []Omission{
		{Kind: "call", Location: at("src/A.java", 12)},
		{Kind: "call", Location: at("src/B.java", 3)},
	}
	mixed := []Omission{
		{Kind: "call"},
		{Kind: "declaration", Location: at("src/B.java", 3)},
	}
	tests := []struct {
		golden    string
		view      View
		omissions []Omission
	}{
		{golden: "console-omissions.txt", view: noReachView(), omissions: calls},
		{golden: "console-omissions-single.txt", view: noReachView(), omissions: calls[:1]},
		{golden: "console-omissions-mixed.txt", view: noReachView(), omissions: mixed},
		{golden: "console-omissions-no-location.txt", view: startNotFoundView(), omissions: mixed[:1]},
	}
	for _, tc := range tests {
		t.Run(tc.golden, func(t *testing.T) {
			view := tc.view
			view.Omissions = sortedOmissions(tc.omissions)

			assertGolden(t, FormatConsole, view, tc.golden)
		})
	}
}

func assertGolden(t *testing.T, format Format, view View, name string) {
	t.Helper()

	want, err := os.ReadFile(filepath.Join("testdata", "golden", name))
	if err != nil {
		t.Fatalf("read golden: %v", err)
	}
	if format == FormatJSON {
		compact := jsontext.Value(want)
		if err := compact.Compact(); err != nil {
			t.Fatalf("compact golden: %v", err)
		}
		want = append(compact, '\n')
	}
	var got bytes.Buffer
	if err := formatters()[format].Format(&got, view); err != nil {
		t.Fatalf("Format() returned error: %v", err)
	}
	if !bytes.Equal(got.Bytes(), want) {
		t.Errorf("Format() output:\n%s\nwant:\n%s", got.Bytes(), want)
	}
}
