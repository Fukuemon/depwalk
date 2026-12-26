package output

import (
	"cmp"
	"fmt"
	"io"
	"slices"

	"github.com/Fukuemon/depwalk/core/internal/graph"
)

// Omission は解析の結果から抜けたもの 1 件。
type Omission struct {
	// Kind は call、declaration、index のどれか。
	Kind            string
	Message         string
	RelatedMethodID string
	// Location は特定できないとき nil。
	Location *graph.SourceLocation
}

const (
	omissionKindCall        = "call"
	omissionMoreHintQuery   = "全件は --format json"
	omissionMoreHintSummary = "全件は --method と --format json を指定"
)

// sortedOmissions は path、開始行、種類の順に並べた copy を返す。位置の無い項目は先頭になる。
func sortedOmissions(omissions []Omission) []Omission {
	sorted := slices.Clone(omissions)
	slices.SortStableFunc(sorted, func(a, b Omission) int {
		aPos := omissionPositionOf(a)
		bPos := omissionPositionOf(b)
		return cmp.Or(
			cmp.Compare(aPos.path, bPos.path),
			cmp.Compare(aPos.startLine, bPos.startLine),
			cmp.Compare(a.Kind, b.Kind),
			cmp.Compare(aPos.startColumn, bPos.startColumn),
			cmp.Compare(a.RelatedMethodID, b.RelatedMethodID),
			cmp.Compare(a.Message, b.Message),
			cmp.Compare(aPos.endLine, bPos.endLine),
			cmp.Compare(aPos.endColumn, bPos.endColumn),
		)
	})
	return sorted
}

type omissionPosition struct {
	path        string
	startLine   int
	startColumn int
	endLine     int
	endColumn   int
}

func omissionPositionOf(omission Omission) omissionPosition {
	if omission.Location == nil {
		return omissionPosition{}
	}
	pos := omissionPosition{
		path:      omission.Location.Path,
		startLine: omission.Location.StartLine,
	}
	if omission.Location.StartColumn != nil {
		pos.startColumn = *omission.Location.StartColumn
	}
	if omission.Location.EndLine != nil {
		pos.endLine = *omission.Location.EndLine
	}
	if omission.Location.EndColumn != nil {
		pos.endColumn = *omission.Location.EndColumn
	}
	return pos
}

// WriteOmissionNotice は --method を省いた実行の要約向けに、抜けの件数と位置を持つ
// 最初の 1 件の場所を人が読む形で書き出す。抜けが無ければ何も書かない。
func WriteOmissionNotice(w io.Writer, omissions []Omission) error {
	if len(omissions) == 0 {
		return nil
	}
	return writeOmissionNotice(w, sortedOmissions(omissions), omissionMoreHintSummary)
}

func writeOmissionNotice(w io.Writer, sorted []Omission, moreHint string) error {
	if len(sorted) == 0 {
		return nil
	}
	found := fmt.Sprintf("%d 件の呼び出し", len(sorted))
	if slices.ContainsFunc(sorted, func(o Omission) bool { return o.Kind != omissionKindCall }) {
		found = fmt.Sprintf("%d か所", len(sorted))
	}
	if _, err := fmt.Fprintf(w, "注意: プロジェクト全体で %sを解析できませんでした。この結果には抜けがあります。\n", found); err != nil {
		return err
	}
	first := slices.IndexFunc(sorted, func(o Omission) bool { return o.Location != nil })
	if first < 0 {
		return nil
	}
	location := sorted[first].Location
	if _, err := fmt.Fprintf(w, "  %s:%d\n", location.Path, location.StartLine); err != nil {
		return err
	}
	if len(sorted) == 1 {
		return nil
	}
	_, err := fmt.Fprintf(w, "  ほか %d 件（%s）\n", len(sorted)-1, moreHint)
	return err
}
