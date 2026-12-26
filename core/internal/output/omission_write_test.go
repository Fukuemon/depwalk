package output_test

import (
	"bytes"
	"encoding/json/v2"
	"reflect"
	"testing"

	"github.com/Fukuemon/depwalk/core/internal/graph"
	"github.com/Fukuemon/depwalk/core/internal/graph/graphtest"
	"github.com/Fukuemon/depwalk/core/internal/output"
	"github.com/Fukuemon/depwalk/core/internal/traversal"
)

func TestWriteOmissionNoticeHintsMethodAndFormatForSummary(t *testing.T) {
	t.Parallel()

	var out bytes.Buffer
	err := output.WriteOmissionNotice(&out, []output.Omission{
		{Kind: "call", Location: &graph.SourceLocation{Path: "src/B.java", StartLine: 20}},
		{Kind: "call", Location: &graph.SourceLocation{Path: "src/A.java", StartLine: 12}},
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
	in := output.Input{
		Graph: g,
		Result: traversal.Result{
			Status: traversal.StatusOK,
			Nodes:  map[string]bool{"method:a": true},
			Depths: map[string]int{"method:a": 0},
			Edges:  map[string]graph.Edge{}, Cycles: map[string]bool{}, DepthCutoffs: map[string]traversal.DepthCutoff{},
		},
		Request: traversal.Request{StartID: "method:a", Direction: graph.DirectionCallee},
		Omissions: []output.Omission{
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
	if err := output.Write(&out, output.FormatJSON, in); err != nil {
		t.Fatalf("Write() error = %v", err)
	}

	// JSON のキー名の変更を検出するため、本番の型を使わずテスト専用の構造体で読む。
	type decodedLocation struct {
		Path        string `json:"path"`
		StartLine   int    `json:"startLine"`
		StartColumn *int   `json:"startColumn"`
		EndLine     *int   `json:"endLine"`
		EndColumn   *int   `json:"endColumn"`
	}
	var doc struct {
		Omissions struct {
			Total int `json:"total"`
			Items []struct {
				Kind           string           `json:"kind"`
				Message        string           `json:"message"`
				SourceLocation *decodedLocation `json:"sourceLocation"`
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
		kind        string
		message     string
		path        string
		startLine   int
		startColumn int
		endLine     int
		endColumn   int
	}
	got := make([]orderKey, 0, len(doc.Omissions.Items))
	for _, item := range doc.Omissions.Items {
		key := orderKey{kind: item.Kind, message: item.Message}
		if item.SourceLocation != nil {
			key.path = item.SourceLocation.Path
			key.startLine = item.SourceLocation.StartLine
			if item.SourceLocation.StartColumn != nil {
				key.startColumn = *item.SourceLocation.StartColumn
			}
			if item.SourceLocation.EndLine != nil {
				key.endLine = *item.SourceLocation.EndLine
			}
			if item.SourceLocation.EndColumn != nil {
				key.endColumn = *item.SourceLocation.EndColumn
			}
		}
		got = append(got, key)
	}
	want := []orderKey{
		{kind: "call", message: "no-loc-a"},
		{kind: "call", message: "no-loc-z"},
		{kind: "call", message: "a-msg", path: "src/A.java", startLine: 10, startColumn: 5, endLine: 10, endColumn: 10},
		{kind: "call", message: "b-msg", path: "src/A.java", startLine: 10, startColumn: 5, endLine: 10, endColumn: 10},
		{kind: "call", message: "same", path: "src/A.java", startLine: 10, startColumn: 5, endLine: 10, endColumn: 30},
		{kind: "call", message: "same", path: "src/A.java", startLine: 10, startColumn: 5, endLine: 11, endColumn: 10},
		{kind: "call", message: "same", path: "src/A.java", startLine: 10, startColumn: 5, endLine: 11, endColumn: 20},
	}
	if !reflect.DeepEqual(got, want) {
		t.Errorf("sorted omissions order =\n%#v\nwant:\n%#v", got, want)
	}
}
