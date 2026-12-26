package output

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"io"

	"github.com/Fukuemon/depwalk/core/internal/graph"
	"github.com/Fukuemon/depwalk/core/internal/traversal"
)

const jsonSchemaVersion = "1.1"

type jsonFormatter struct{}

func (jsonFormatter) Format(w io.Writer, view View) error {
	document, err := json.Marshal(newJSONDocument(view),
		json.Deterministic(true),
		jsontext.EscapeForHTML(true),
		jsontext.EscapeForJS(true),
	)
	if err != nil {
		return err
	}
	_, err = w.Write(append(document, '\n'))
	return err
}

type jsonDocument struct {
	SchemaVersion string           `json:"schemaVersion"`
	Status        traversal.Status `json:"status"`
	Omissions     jsonOmissions    `json:"omissions"`
	Direction     graph.Direction  `json:"direction"`
	Start         string           `json:"start"`
	Nodes         []jsonNode       `json:"nodes"`
	Edges         []jsonEdge       `json:"edges"`
	DepthCutoffs  []jsonCutoff     `json:"depthCutoffs"`
}

type jsonOmissions struct {
	Total int            `json:"total"`
	Items []jsonOmission `json:"items"`
}

type jsonOmission struct {
	Kind            string              `json:"kind"`
	Message         string              `json:"message"`
	RelatedMethodID string              `json:"relatedMethodId,omitempty"`
	Source          *jsonSourceLocation `json:"sourceLocation,omitempty"`
}

type jsonNode struct {
	MethodID      string              `json:"methodId"`
	QualifiedName string              `json:"qualifiedName"`
	Signature     string              `json:"signature"`
	MinDepth      int                 `json:"minDepth"`
	Source        *jsonSourceLocation `json:"sourceLocation,omitempty"`
	Metadata      map[string]any      `json:"metadata,omitempty"`
}

type jsonEdge struct {
	EdgeID         string              `json:"edgeId"`
	CallerMethodID string              `json:"callerMethodId"`
	CalleeMethodID string              `json:"calleeMethodId"`
	Cycle          bool                `json:"cycle"`
	CallSite       *jsonSourceLocation `json:"callSite,omitempty"`
	Metadata       map[string]any      `json:"metadata,omitempty"`
}

type jsonCutoff struct {
	EdgeID         string              `json:"edgeId"`
	CallerMethodID string              `json:"callerMethodId"`
	CalleeMethodID string              `json:"calleeMethodId"`
	TargetMethodID string              `json:"targetMethodId"`
	TargetMinDepth int                 `json:"targetMinDepth"`
	CallSite       *jsonSourceLocation `json:"callSite,omitempty"`
}

// jsonSourceLocation は graph 所有の source location を、JSON 出力 schema の
// field 名で直列化する (Analyzer Protocol と同じ名前)。
type jsonSourceLocation struct {
	Path        string `json:"path"`
	StartLine   int    `json:"startLine"`
	StartColumn *int   `json:"startColumn,omitempty"`
	EndLine     *int   `json:"endLine,omitempty"`
	EndColumn   *int   `json:"endColumn,omitempty"`
}

func jsonLocation(location *graph.SourceLocation) *jsonSourceLocation {
	if location == nil {
		return nil
	}
	return &jsonSourceLocation{
		Path:        location.Path,
		StartLine:   location.StartLine,
		StartColumn: location.StartColumn,
		EndLine:     location.EndLine,
		EndColumn:   location.EndColumn,
	}
}

func newJSONDocument(view View) jsonDocument {
	document := jsonDocument{
		SchemaVersion: jsonSchemaVersion,
		Status:        view.Status,
		Omissions:     jsonOmissions{Total: len(view.Omissions), Items: make([]jsonOmission, 0, len(view.Omissions))},
		Direction:     view.Direction,
		Start:         view.Start.ID,
		Nodes:         make([]jsonNode, 0, len(view.Nodes)),
		Edges:         make([]jsonEdge, 0, len(view.Edges)),
		DepthCutoffs:  make([]jsonCutoff, 0, len(view.Cutoffs)),
	}
	for _, omission := range view.Omissions {
		document.Omissions.Items = append(document.Omissions.Items, jsonOmission{
			Kind: omission.Kind, Message: omission.Message,
			RelatedMethodID: omission.RelatedMethodID, Source: jsonLocation(omission.Location),
		})
	}
	for _, node := range view.Nodes {
		document.Nodes = append(document.Nodes, jsonNode{
			MethodID: node.ID, QualifiedName: node.QualifiedName, Signature: node.Signature,
			MinDepth: node.MinDepth, Source: jsonLocation(node.Source), Metadata: node.Metadata,
		})
	}
	for _, edge := range view.Edges {
		document.Edges = append(document.Edges, jsonEdge{
			EdgeID: edge.ID, CallerMethodID: edge.CallerID, CalleeMethodID: edge.CalleeID,
			Cycle: edge.Cycle, CallSite: jsonLocation(edge.CallSite), Metadata: edge.Metadata,
		})
	}
	for _, cutoff := range view.Cutoffs {
		document.DepthCutoffs = append(document.DepthCutoffs, jsonCutoff{
			EdgeID: cutoff.EdgeID, CallerMethodID: cutoff.CallerID, CalleeMethodID: cutoff.CalleeID,
			TargetMethodID: cutoff.TargetMethodID, TargetMinDepth: cutoff.TargetMinDepth, CallSite: jsonLocation(cutoff.CallSite),
		})
	}
	return document
}
