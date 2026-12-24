package protocol_test

import (
	"errors"
	"strings"
	"testing"

	"github.com/Fukuemon/depwalk/core/internal/protocol"
)

const (
	diagnosticHead   = `{"schemaVersion":"1","recordType":"diagnostic","severity":"info","code":"A"`
	methodSymbolHead = `{"schemaVersion":"1","recordType":"methodSymbol","methodId":"m","language":"java","symbolKind":"method","qualifiedName":"q","signature":"s"`
	callEdgeHead     = `{"schemaVersion":"1","recordType":"callEdge","edgeId":"e","callerMethodId":"a","calleeMethodId":"b"`
	errorHead        = `{"schemaVersion":"1","recordType":"error","code":"C","message":"m"`
	requestHead      = `{"schemaVersion":"1","recordType":"analysisRequest","requestId":"r","workspaceRoot":"/w","language":"java"`
)

func TestParseRecordRejectsDuplicateKeysAtAnyDepth(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name string
		line string
	}{
		{name: "escaped spelling of the same key", line: diagnosticHead + `,"message":"one","mess\u0061ge":"two"}`},
		{name: "inside an ignored top-level field", line: diagnosticHead + `,"message":"m","extra":{"k":1,"k":2}}`},
		{name: "ignored top-level field twice", line: diagnosticHead + `,"message":"m","extra":1,"extra":2}`},
		{name: "inside an array inside metadata", line: diagnosticHead + `,"message":"m","metadata":{"a":[{"k":1,"k":2}]}}`},
		{name: "two lone surrogates read as the same key", line: diagnosticHead + `,"message":"m","metadata":{"\ud800":1,"\udc00":2}}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()

			assertParseRecordValidationError(t, []byte(tt.line))
		})
	}
}

func TestParseRecordReplacesLoneSurrogateEscapes(t *testing.T) {
	t.Parallel()

	record, err := protocol.ParseRecord([]byte(diagnosticHead + `,"message":"a\ud800b"}`))
	if err != nil {
		t.Fatalf("ParseRecord() error = %v", err)
	}
	if got, want := record.(protocol.Diagnostic).Message, "a\uFFFDb"; got != want {
		t.Fatalf("Message = %q, want %q", got, want)
	}
}

func TestParseRecordAcceptsIgnoredAndNullFields(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name string
		line string
	}{
		{name: "case variant beside the exact top-level name", line: diagnosticHead + `,"message":"m","Message":1,"Code":{}}`},
		{name: "field of another record type with unknown members", line: methodSymbolHead + `,"callSite":{"bogus":1},"details":[{"bogus":1}],"entrypoints":"x"}`},
		{name: "null sourceLocation and metadata", line: methodSymbolHead + `,"sourceLocation":null,"metadata":null}`},
		{name: "null callSite", line: callEdgeHead + `,"callSite":null}`},
		{name: "null details", line: errorHead + `,"details":null}`},
		{name: "null detail members", line: errorHead + `,"details":[{"code":"C","message":"m","sourceLocation":null,"metadata":null}]}`},
		{name: "null include and entrypoints", line: requestHead + `,"include":null,"entrypoints":null}`},
		{name: "number out of float64 range in metadata", line: methodSymbolHead + `,"metadata":{"n":1e400}}`},
		{name: "trailing CRLF", line: diagnosticHead + `,"message":"m"}` + "\r\n"},
		{name: "nesting at the depth limit", line: diagnosticHead + `,"message":"m","metadata":` + nestedObjects(9999) + `}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()

			if _, err := protocol.ParseRecord([]byte(tt.line)); err != nil {
				t.Fatalf("ParseRecord() error = %v", err)
			}
		})
	}
}

func TestParseRecordRejectsNonConformingValues(t *testing.T) {
	t.Parallel()

	location := func(startLine string) string {
		return methodSymbolHead + `,"sourceLocation":{"path":"a.java","startLine":` + startLine + `}}`
	}
	tests := []struct {
		name string
		line string
	}{
		{name: "top-level array", line: `[]`},
		{name: "top-level string", line: `"x"`},
		{name: "byte order mark", line: "\uFEFF" + diagnosticHead + `,"message":"m"}`},
		{name: "integer written with a fraction", line: location("1.0")},
		{name: "integer written with an exponent", line: location("1e2")},
		{name: "integer out of range", line: location("99999999999999999999")},
		{name: "integer written as a string", line: location(`"1"`)},
		{name: "nesting beyond the depth limit", line: diagnosticHead + `,"message":"m","metadata":` + nestedObjects(10000) + `}`},
		{name: "metadata that is not an object", line: diagnosticHead + `,"message":"m","metadata":[]}`},
		{name: "recordType that is not a string", line: `{"schemaVersion":"1","recordType":1}`},
		{name: "null entrypoint", line: requestHead + `,"entrypoints":[null]}`},
		{name: "null include element", line: requestHead + `,"include":[null]}`},
		{name: "unknown entrypoint field", line: requestHead + `,"entrypoints":[{"qualifiedName":"q","extra":1}]}`},
		{name: "unknown sourceLocation field", line: diagnosticHead + `,"message":"m","sourceLocation":{"path":"a","startLine":1,"extra":1}}`},
		{name: "unknown callSite field", line: callEdgeHead + `,"callSite":{"path":"a","startLine":1,"extra":1}}`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()

			assertParseRecordValidationError(t, []byte(tt.line))
		})
	}
}

// Core が組み立てる文言は stderr に出るので、全文を固定する。
func TestParseRecordErrorMessages(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name string
		line string
		want string
	}{
		{name: "empty line", line: "  \n", want: `jsonl: empty line`},
		{name: "invalid UTF-8", line: diagnosticHead + ",\"message\":\"\xff\"}", want: `jsonl: invalid UTF-8`},
		{name: "multiple values", line: `{} {}`, want: `jsonl: multiple JSON values`},
		{name: "duplicate key", line: `{"a":{"b\n":1,"b\n":2}}`, want: `jsonl: duplicate key "b\n"`},
		{name: "duplicate key containing a slash", line: `{"a/~":1,"a/~":2}`, want: `jsonl: duplicate key "a/~"`},
		{name: "top-level null", line: `null`, want: `recordType: is required`},
		{name: "unsupported recordType", line: `{"recordType":"x"}`, want: `recordType: unsupported "x"`},
		{name: "null recordType", line: `{"recordType":null}`, want: `recordType: unsupported ""`},
		{name: "unknown sourceLocation field", line: methodSymbolHead + `,"sourceLocation":{"Path":"a","startLine":1}}`, want: `sourceLocation: unknown field "Path"`},
		{name: "unknown callSite field", line: callEdgeHead + `,"callSite":{"x/y":1}}`, want: `callSite: unknown field "x/y"`},
		{name: "unknown entrypoint field", line: requestHead + `,"entrypoints":[{"qualifiedName":"q"},{"qualifiedname":"q"}]}`, want: `entrypoints[1]: unknown field "qualifiedname"`},
		{name: "unknown detail field", line: errorHead + `,"details":[{"code":"C","message":"m","extra":1}]}`, want: `details[0]: unknown field "extra"`},
		{name: "unknown detail sourceLocation field", line: errorHead + `,"details":[{"code":"C","message":"m"},{"sourceLocation":{"Path":"a"}}]}`, want: `details[1].sourceLocation: unknown field "Path"`},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()

			assertParseRecordError(t, tt.line, func(got string) bool { return got == tt.want }, tt.want)
		})
	}
}

// 後半の文言は標準ライブラリのものなので、Core が付ける field 名だけを固定する。
func TestParseRecordErrorFields(t *testing.T) {
	t.Parallel()

	tests := []struct {
		name string
		line string
		want string
	}{
		{name: "syntax", line: `not-json`, want: "jsonl: "},
		{name: "type mismatch", line: diagnosticHead + `,"message":1}`, want: "jsonl: "},
		{name: "recordType type mismatch", line: `{"recordType":1}`, want: "recordType: "},
		{name: "sourceLocation is not an object", line: methodSymbolHead + `,"sourceLocation":"x"}`, want: "sourceLocation: "},
		{name: "callSite is not an object", line: callEdgeHead + `,"callSite":[]}`, want: "callSite: "},
		{name: "entrypoints is not an array", line: requestHead + `,"entrypoints":{}}`, want: "entrypoints: "},
		{name: "entrypoint is not an object", line: requestHead + `,"entrypoints":[1]}`, want: "entrypoints[0]: "},
		{name: "details is not an array", line: errorHead + `,"details":{}}`, want: "details: "},
		{name: "detail is not an object", line: errorHead + `,"details":[1]}`, want: "details[0]: "},
		{name: "detail sourceLocation is not an object", line: errorHead + `,"details":[{"sourceLocation":1}]}`, want: "details[0].sourceLocation: "},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			t.Parallel()

			assertParseRecordError(t, tt.line, func(got string) bool { return strings.HasPrefix(got, tt.want) }, tt.want+"...")
		})
	}
}

func assertParseRecordError(t *testing.T, line string, match func(string) bool, want string) {
	t.Helper()

	var validationError protocol.ValidationError
	_, err := protocol.ParseRecord([]byte(line))
	if !errors.As(err, &validationError) {
		t.Fatalf("ParseRecord() error = %v, want ValidationError", err)
	}
	if got := err.Error(); !match(got) {
		t.Fatalf("ParseRecord() error = %q, want %q", got, want)
	}
}

// nestedObjects は深さ depth の object を返す。record 自体を足すと depth+1 段になる。
func nestedObjects(depth int) string {
	return strings.Repeat(`{"a":`, depth) + `1` + strings.Repeat(`}`, depth)
}
