package protocol

import (
	"errors"
	"testing"
)

func TestDiagnosticsToDomainCarriesOmission(t *testing.T) {
	t.Parallel()

	diagnostics := diagnosticsToDomain([]Diagnostic{
		{Code: "A", Omission: OmissionCall},
		{Code: "B"},
	})

	if got := diagnostics[0].Omission; got != "call" {
		t.Errorf("Omission = %q, want call", got)
	}
	if got := diagnostics[1].Omission; got != "" {
		t.Errorf("Omission of a record without omission = %q, want empty", got)
	}
}

func TestParseRecordAcceptsDiagnosticWithoutOmission(t *testing.T) {
	t.Parallel()

	record, err := ParseRecord(fixtureLines(t, fixturePath("records", "valid", "diagnostic.jsonl"))[0])
	if err != nil {
		t.Fatalf("ParseRecord() error = %v", err)
	}
	if got := record.(Diagnostic).Omission; got != "" {
		t.Errorf("Omission = %q, want empty", got)
	}
}

func TestParseRecordRejectsEmptyOmission(t *testing.T) {
	t.Parallel()

	_, err := ParseRecord(readFixture(t, fixturePath("records", "invalid", "empty-omission.jsonl")))
	var validationError ValidationError
	if !errors.As(err, &validationError) {
		t.Fatalf("ParseRecord() error = %v, want ValidationError", err)
	}
	if validationError.Field != "omission" {
		t.Errorf("ValidationError.Field = %q, want omission", validationError.Field)
	}
}
