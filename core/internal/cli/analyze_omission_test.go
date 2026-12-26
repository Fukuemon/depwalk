package cli

import (
	"bytes"
	"io"
	"strings"
	"testing"
)

const omissionNotice = "注意: プロジェクト全体で 1 件の呼び出しを解析できませんでした。この結果には抜けがあります。\n  src/A.java:12\n"

func TestAnalyzeCommandReportsOmissions(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name string
		args []string
		want string
	}{
		{name: "summary", want: "analyzed 1 method(s), 0 call edge(s)\n" + omissionNotice},
		{name: "console query", args: []string{"--method=com.example.Service#find"},
			want: "com.example.Service#find()\n└─ (呼び出し元なし)\n" + omissionNotice},
		{name: "json query", args: []string{"--method=com.example.Service#find", "--format=json"},
			want: `"omissions":{"total":1,"items":[{"kind":"call","message":"lost","sourceLocation":{"path":"src/A.java","startLine":12}}]}`},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()

			cmd := newAnalyzeCommand()
			var stdout bytes.Buffer
			cmd.SetOut(&stdout)
			cmd.SetErr(io.Discard)
			cmd.SetArgs(append([]string{
				t.TempDir(), "--language=java", "--analyzer-cmd=" + fakeAnalyzerCommand(t, "omissions"),
			}, tc.args...))

			if err := cmd.Execute(); err != nil {
				t.Fatalf("Execute() error = %v", err)
			}
			if !strings.Contains(stdout.String(), tc.want) {
				t.Errorf("stdout = %q, want to contain %q", stdout.String(), tc.want)
			}
		})
	}
}

func TestAnalyzeCommandKeepsStdoutEmptyOnFailureWithJSONFormat(t *testing.T) {
	t.Parallel()

	cmd := newAnalyzeCommand()
	var stdout, stderr bytes.Buffer
	cmd.SetOut(&stdout)
	cmd.SetErr(&stderr)
	cmd.SetArgs([]string{
		t.TempDir(), "--language=java", "--format=json", "--method=a#b",
		"--analyzer-cmd=" + fakeAnalyzerCommand(t, "error-with-details"),
	})

	if err := cmd.Execute(); err == nil {
		t.Fatal("Execute() error = nil, want error")
	}
	if stdout.Len() != 0 {
		t.Errorf("stdout = %q, want empty", stdout.String())
	}
	if !strings.Contains(stderr.String(), "module-b/src/App.java:12") {
		t.Errorf("stderr = %q, want the failure location", stderr.String())
	}
}
