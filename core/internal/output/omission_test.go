package output

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/Fukuemon/depwalk/core/internal/graph"
	"github.com/Fukuemon/depwalk/core/internal/graph/graphtest"
	"github.com/Fukuemon/depwalk/core/internal/traversal"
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

func TestWriteOmissionNoticeHintsMethodAndFormatForSummary(t *testing.T) {
	t.Parallel()

	var out bytes.Buffer
	err := WriteOmissionNotice(&out, []Omission{
		{Kind: "call", Location: at("src/B.java", 20)},
		{Kind: "call", Location: at("src/A.java", 12)},
	})
	if err != nil {
		t.Fatalf("WriteOmissionNotice() error = %v", err)
	}
	want := "注意: プロジェクト全体で 2 件の呼び出しを解析できませんでした。この結果には抜けがあります。\n" +
		"  src/A.java:12\n" +
		"  ほか 1 件（全件は --method と --format json を指定）\n"
	if out.String() != want {
		t.Errorf("WriteOmissionNotice() =\n%s\nwant:\n%s", out.String(), want)
	}
}

func TestWriteSortsUnsortedOmissionsDeterministically(t *testing.T) {
	t.Parallel()

	intPtr := func(v int) *int { return &v }
	loc := func(path string, startLine, startCol, endLine, endCol int) *graph.SourceLocation {
		return &graph.SourceLocation{
			Path: path, StartLine: startLine,
			StartColumn: intPtr(startCol), EndLine: intPtr(endLine), EndColumn: intPtr(endCol),
		}
	}

	g := graphtest.NewBuilder().Node("method:a").Build()
	// 位置なし、message だけの差、終了行・終了列だけの差を含む逆順の入力をそのまま output.Write に渡す。
	in := Input{
		Graph: g,
		Result: traversal.Result{
			Status: traversal.StatusOK,
			Nodes:  map[string]bool{"method:a": true},
			Depths: map[string]int{"method:a": 0},
			Edges:  map[string]graph.Edge{}, Cycles: map[string]bool{}, DepthCutoffs: map[string]traversal.DepthCutoff{},
		},
		Request: traversal.Request{StartID: "method:a", Direction: graph.DirectionCallee},
		Omissions: []Omission{
			{Kind: "call", Message: "same", Location: loc("src/A.java", 10, 5, 11, 20)},
			{Kind: "call", Message: "same", Location: loc("src/A.java", 10, 5, 11, 10)},
			{Kind: "call", Message: "same", Location: loc("src/A.java", 10, 5, 10, 30)},
			{Kind: "call", Message: "b-msg", Location: loc("src/A.java", 10, 5, 10, 10)},
			{Kind: "call", Message: "a-msg", Location: loc("src/A.java", 10, 5, 10, 10)},
			{Kind: "call", Message: "no-loc-z"},
			{Kind: "call", Message: "no-loc-a"},
		},
	}

	var out bytes.Buffer
	if err := Write(&out, FormatJSON, in); err != nil {
		t.Fatalf("Write() error = %v", err)
	}

	var doc struct {
		Omissions struct {
			Total int `json:"total"`
			Items []struct {
				Message        string              `json:"message"`
				SourceLocation *jsonSourceLocation `json:"sourceLocation"`
			} `json:"items"`
		} `json:"omissions"`
	}
	if err := json.Unmarshal(out.Bytes(), &doc); err != nil {
		t.Fatalf("json.Unmarshal() error = %v", err)
	}
	if doc.Omissions.Total != len(in.Omissions) {
		t.Fatalf("omissions.total = %d, want %d", doc.Omissions.Total, len(in.Omissions))
	}

	type orderKey struct {
		message   string
		endLine   int
		endColumn int
	}
	got := make([]orderKey, 0, len(doc.Omissions.Items))
	for _, item := range doc.Omissions.Items {
		var endLine, endCol int
		if item.SourceLocation != nil {
			if item.SourceLocation.EndLine != nil {
				endLine = *item.SourceLocation.EndLine
			}
			if item.SourceLocation.EndColumn != nil {
				endCol = *item.SourceLocation.EndColumn
			}
		}
		got = append(got, orderKey{message: item.Message, endLine: endLine, endColumn: endCol})
	}
	want := []orderKey{
		{message: "no-loc-a"},
		{message: "no-loc-z"},
		{message: "a-msg", endLine: 10, endColumn: 10},
		{message: "b-msg", endLine: 10, endColumn: 10},
		{message: "same", endLine: 10, endColumn: 30},
		{message: "same", endLine: 11, endColumn: 10},
		{message: "same", endLine: 11, endColumn: 20},
	}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("sorted omissions order =\n%#v\nwant:\n%#v", got, want)
	}
}
