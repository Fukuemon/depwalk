package cli

import (
	"bytes"
	"errors"
	"io"
	"strings"
	"testing"
)

const omissionNotice = "注意: プロジェクト全体で 1 件の呼び出しを解析できませんでした。この結果には抜けがあります。\n  src/A.java:12\n"

func TestAnalyzeCommandReportsOmissions(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name     string
		scenario string
		args     []string
		want     string
	}{
		{name: "summary", scenario: "omissions", want: "analyzed 1 method(s), 0 call edge(s)\n" + omissionNotice},
		{
			name:     "summary with multiple omissions",
			scenario: "omissions-multiple",
			want: "analyzed 1 method(s), 0 call edge(s)\n" +
				"注意: プロジェクト全体で 2 件の呼び出しを解析できませんでした。この結果には抜けがあります。\n" +
				"  src/A.java:12\n" +
				"  ほか 1 件（全件は --method と --format json を指定）\n",
		},
		{name: "console query", scenario: "omissions", args: []string{"--method=com.example.Service#find"},
			want: "com.example.Service#find()\n└─ (呼び出し元なし)\n" + omissionNotice},
		{name: "json query", scenario: "omissions", args: []string{"--method=com.example.Service#find", "--format=json"},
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
				t.TempDir(), "--language=java", "--analyzer-cmd=" + fakeAnalyzerCommand(t, tc.scenario),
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

func TestAnalyzeCommandReturnsExitCode1WhenSummaryWriteFails(t *testing.T) {
	t.Parallel()

	calls := 0
	failFirstWrite := writerFunc(func(p []byte) (int, error) {
		calls++
		if calls == 1 {
			return 0, errors.New("broken pipe")
		}
		return len(p), nil
	})

	cmd := newAnalyzeCommand()
	cmd.SetOut(failFirstWrite)
	cmd.SetErr(io.Discard)
	cmd.SetArgs([]string{
		t.TempDir(), "--language=java", "--analyzer-cmd=" + fakeAnalyzerCommand(t, "omissions"),
	})

	err := cmd.Execute()
	if err == nil {
		t.Fatal("Execute() error = nil, want write summary error")
	}
	if got := ExitCode(err); got != 1 {
		t.Errorf("ExitCode(err) = %d, want 1 (err = %v)", got, err)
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
