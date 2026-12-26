package protocol

import (
	"bytes"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"
)

// ParseRecord は JSONL の 1 行を parse して検証する。
//
// field 名は大文字と小文字を区別して対応づける。record の最上位の未知の field は
// 無視し、入れ子の object の未知の field は拒否する。metadata の数値は
// [jsontext.Value] のまま持つ。対になっていない surrogate の escape は U+FFFD にする。
func ParseRecord(line []byte) (Record, error) {
	line = bytes.TrimSuffix(line, []byte("\n"))
	line = bytes.TrimSuffix(line, []byte("\r"))
	if len(bytes.TrimSpace(line)) == 0 {
		return nil, invalid("jsonl", "empty line")
	}
	// decode は対になっていない surrogate の escape を受け付ける設定にする。
	// その設定は不正な byte 列も通すので、ここで拒否する。
	if !utf8.Valid(line) {
		return nil, invalid("jsonl", "invalid UTF-8")
	}
	if err := checkSingleValue(line); err != nil {
		return nil, err
	}

	var raw map[string]jsontext.Value
	if err := json.Unmarshal(line, &raw, jsontext.AllowInvalidUTF8(true)); err != nil {
		return nil, decodeError(err)
	}

	recordType, err := readRecordType(raw)
	if err != nil {
		return nil, err
	}

	var record Record
	switch recordType {
	case RecordTypeAnalysisRequest:
		record, err = decodeRecord[AnalysisRequest](line)
	case RecordTypeMethodSymbol:
		record, err = decodeRecord[MethodSymbol](line)
	case RecordTypeCallEdge:
		record, err = decodeRecord[CallEdge](line)
	case RecordTypeDiagnostic:
		record, err = decodeRecord[Diagnostic](line)
		if err == nil {
			diagnostic := record.(Diagnostic)
			if _, present := raw["omission"]; present && diagnostic.Omission == "" {
				diagnostic.omissionExplicitlyEmpty = true
				record = diagnostic
			}
		}
	case RecordTypeError:
		record, err = decodeRecord[AnalyzerError](line)
	default:
		return nil, invalid("recordType", fmt.Sprintf("unsupported %q", recordType))
	}
	if err != nil {
		return nil, err
	}

	if err := record.Validate(); err != nil {
		return nil, err
	}
	return record, nil
}

// checkSingleValue は line が 1 つの JSON 値だけからなり、どの object にも
// 重複した key がないことを確かめる。
func checkSingleValue(line []byte) error {
	decoder := jsontext.NewDecoder(bytes.NewReader(line), jsontext.AllowInvalidUTF8(true))
	if _, err := decoder.ReadValue(); err != nil {
		return syntaxError(err)
	}
	if _, err := decoder.ReadToken(); err != io.EOF {
		if err != nil {
			return syntaxError(err)
		}
		return invalid("jsonl", "multiple JSON values")
	}
	return nil
}

func syntaxError(err error) error {
	var syntactic *jsontext.SyntacticError
	if !errors.As(err, &syntactic) {
		return invalid("jsonl", err.Error())
	}
	if errors.Is(err, jsontext.ErrDuplicateName) {
		return invalid("jsonl", fmt.Sprintf("duplicate key %q", syntactic.JSONPointer.LastToken()))
	}
	// 全文は byte の位置と JSON Pointer を含み、stderr の行が長くなるので、原因だけを出す。
	return invalid("jsonl", syntactic.Err.Error())
}

func readRecordType(raw map[string]jsontext.Value) (RecordType, error) {
	value, ok := raw["recordType"]
	if !ok {
		return "", invalid("recordType", "is required")
	}
	var recordType RecordType
	if err := json.Unmarshal(value, &recordType, jsontext.AllowInvalidUTF8(true)); err != nil {
		return "", invalid("recordType", err.Error())
	}
	return recordType, nil
}

func decodeRecord[T Record](line []byte) (Record, error) {
	var record T
	err := json.Unmarshal(line, &record,
		jsontext.AllowInvalidUTF8(true),
		json.WithUnmarshalers(json.UnmarshalFromFunc(unmarshalNumberAsValue)),
	)
	if err != nil {
		return nil, decodeError(err)
	}
	return record, nil
}

// unmarshalNumberAsValue は any へ decode する数値を、十進表記のまま持つ。
// float64 にすると、精度を超える整数が parse と直列化の往復で壊れる。
func unmarshalNumberAsValue(decoder *jsontext.Decoder, out *any) error {
	if decoder.PeekKind() != jsontext.KindNumber {
		return errors.ErrUnsupported
	}
	value, err := decoder.ReadValue()
	if err != nil {
		return err
	}
	*out = value.Clone()
	return nil
}

// UnmarshalJSONFrom は、未知の field を持つ object を拒否して decode する。
func (l *SourceLocation) UnmarshalJSONFrom(decoder *jsontext.Decoder) error {
	type sourceLocation SourceLocation
	return json.UnmarshalDecode(decoder, (*sourceLocation)(l), json.RejectUnknownMembers(true))
}

// UnmarshalJSONFrom は、未知の field を持つ object を拒否して decode する。
func (s *MethodSelector) UnmarshalJSONFrom(decoder *jsontext.Decoder) error {
	type methodSelector MethodSelector
	return json.UnmarshalDecode(decoder, (*methodSelector)(s), json.RejectUnknownMembers(true))
}

// UnmarshalJSONFrom は、未知の field を持つ object を拒否して decode する。
func (d *FailureDetail) UnmarshalJSONFrom(decoder *jsontext.Decoder) error {
	type failureDetail FailureDetail
	return json.UnmarshalDecode(decoder, (*failureDetail)(d), json.RejectUnknownMembers(true))
}

// nestedFieldPointer は、record の中で object か配列を置く位置に一致する。
var nestedFieldPointer = regexp.MustCompile(`^/(sourceLocation|callSite|entrypoints(/\d+)?|details(/\d+(/sourceLocation)?)?)$`)

func decodeError(err error) error {
	var semantic *json.SemanticError
	if !errors.As(err, &semantic) {
		return invalid("jsonl", err.Error())
	}
	if errors.Is(err, json.ErrUnknownName) {
		return invalid(
			fieldPath(semantic.JSONPointer.Parent()),
			fmt.Sprintf("unknown field %q", semantic.JSONPointer.LastToken()),
		)
	}
	if nestedFieldPointer.MatchString(string(semantic.JSONPointer)) {
		return invalid(fieldPath(semantic.JSONPointer), err.Error())
	}
	return invalid("jsonl", err.Error())
}

// fieldPath は JSON Pointer を "details[0].sourceLocation" の形にする。
func fieldPath(pointer jsontext.Pointer) string {
	var path strings.Builder
	for token := range pointer.Tokens() {
		if _, err := strconv.Atoi(token); err == nil {
			fmt.Fprintf(&path, "[%s]", token)
			continue
		}
		if path.Len() > 0 {
			path.WriteByte('.')
		}
		path.WriteString(token)
	}
	return path.String()
}
