package cli

import (
	"bytes"
	"io"
	"testing"
)

// fidelityMetadata は、直列化の設定で結果が変わる値を集めた metadata。
// key の順、HTML と U+2028 の escape、数値の表記、null と空の値を含む。
const fidelityMetadata = `{"zeta":1,"Alpha":2,"é":3,"a10":4,"a2":5,"b":6,"a":7,` +
	`"html":"<b>&\u2028\u2029","nums":[1.0,1E5,-0,9007199254740993,1e400,0.1000],` +
	`"nested":{"y":null,"x":{},"w":[],"v":true,"u":"\ud800","t":"\b\f\n\u0000/"}}`

// fidelityMetadataRendered は fidelityMetadata を stdout と stderr に書いた形。
const fidelityMetadataRendered = `{"Alpha":2,"a":7,"a10":4,"a2":5,"b":6,"html":"\u003cb\u003e\u0026\u2028\u2029","nested":{"t":"\b\f\n\u0000/","u":"�","v":true,"w":[],"x":{},"y":null},"nums":[1.0,1E5,-0,9007199254740993,1e400,0.1000],"zeta":1,"é":3}`

func TestAnalyzeCommandWritesJSONBytes(t *testing.T) {
	t.Parallel()

	cmd := newAnalyzeCommand()
	var stdout bytes.Buffer
	cmd.SetOut(&stdout)
	cmd.SetErr(io.Discard)
	cmd.SetArgs([]string{
		t.TempDir(),
		"--language=java",
		"--analyzer-cmd=" + fakeAnalyzerCommand(t, "json-fidelity"),
		"--method=example.A#<init>(a&b)",
		"--direction=callee",
		"--format=json",
	})

	if err := cmd.Execute(); err != nil {
		t.Fatalf("Execute() error = %v", err)
	}
	want := `{"schemaVersion":"1.1","status":"ok","omissions":{"total":0,"items":[]},"direction":"callee","start":"m:\u003ca\u003e",` +
		`"nodes":[{"methodId":"m:\u003ca\u003e","qualifiedName":"example.A.\u003cinit\u003e","signature":"example.A#\u003cinit\u003e(a\u0026b)","minDepth":0,` +
		`"sourceLocation":{"path":"src/A.java","startLine":1,"startColumn":2,"endLine":3,"endColumn":4},"metadata":` +
		fidelityMetadataRendered +
		`},{"methodId":"m:b","qualifiedName":"example.B.run","signature":"example.B#run()","minDepth":1}],` +
		`"edges":[{"edgeId":"e:1","callerMethodId":"m:\u003ca\u003e","calleeMethodId":"m:b","cycle":false,"callSite":{"path":"src/A.java","startLine":2},"metadata":` +
		fidelityMetadataRendered +
		`}],"depthCutoffs":[]}` + "\n"
	if got := stdout.String(); got != want {
		t.Fatalf("stdout:\n%q\nwant:\n%q", got, want)
	}
}

func TestAnalyzeCommandRendersFailureMetadataBytes(t *testing.T) {
	t.Parallel()

	cmd := newAnalyzeCommand()
	var stderr bytes.Buffer
	cmd.SetOut(io.Discard)
	cmd.SetErr(&stderr)
	cmd.SetArgs([]string{
		t.TempDir(),
		"--language=java",
		"--analyzer-cmd=" + fakeAnalyzerCommand(t, "json-fidelity-error"),
	})

	if err := cmd.Execute(); err == nil {
		t.Fatal("Execute() error = nil, want error for a fatal analyzer error record")
	}
	want := "Error: analyzer reported a fatal error: C<&>: m\n  metadata " +
		fidelityMetadataRendered +
		"\ndetail[0] D: d\n  metadata " +
		fidelityMetadataRendered +
		"\n"
	if got := stderr.String(); got != want {
		t.Fatalf("stderr:\n%q\nwant:\n%q", got, want)
	}
}
