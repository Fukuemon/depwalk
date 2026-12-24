package protocol

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/Fukuemon/depwalk/core/internal/analyzer"
)

// Analyzer の stdin へ送る要求の行は、別プロセスとの契約なので byte 単位で固定する。
func TestClientSendsRequestLineBytes(t *testing.T) {
	t.Parallel()

	captured := filepath.Join(t.TempDir(), "request.jsonl")
	client := NewClient(analyzer.Command{Path: "/bin/sh", Args: []string{"-c", `cat > "$1"`, "sh", captured}})
	request := AnalysisRequest{
		SchemaVersion: SchemaVersion,
		RecordType:    RecordTypeAnalysisRequest,
		RequestID:     "r1",
		WorkspaceRoot: "/w/<a>&\u2028\u2029\xff",
		SourceRoots:   []string{"src"},
		Language:      LanguageJava,
		Include:       []string{"**/*.java"},
		AnalysisMode:  AnalysisModeFullGraph,
		Metadata: Metadata{
			"zeta":      []string{},
			"classpath": []string{"/a.jar", "/b&c.jar"},
			"a2":        []string{"y"},
			"a10":       []string{"x"},
			"Alpha":     []string{"z"},
			"é":         []string{"e"},
			"b":         []string{"b"},
			"a":         []string{"a"},
		},
	}
	if _, err := client.Run(request, nil); err != nil {
		t.Fatalf("Run() error = %v", err)
	}

	got, err := os.ReadFile(captured)
	if err != nil {
		t.Fatalf("ReadFile() error = %v", err)
	}
	want := `{"schemaVersion":"1","recordType":"analysisRequest","requestId":"r1",` +
		`"workspaceRoot":"/w/\u003ca\u003e\u0026\u2028\u2029` + "\uFFFD" + `",` +
		`"sourceRoots":["src"],"language":"java","include":["**/*.java"],"analysisMode":"fullGraph",` +
		`"metadata":{"Alpha":["z"],"a":["a"],"a10":["x"],"a2":["y"],"b":["b"],"classpath":["/a.jar","/b\u0026c.jar"],"zeta":[],"é":["e"]}}` + "\n"
	if string(got) != want {
		t.Fatalf("request line:\n%q\nwant:\n%q", got, want)
	}
}
