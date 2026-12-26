package protocol

import "testing"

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
