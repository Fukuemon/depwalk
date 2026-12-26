package e2e

import (
	"encoding/json/v2"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func TestCLISpringDiIndexFailureOmissionSanitizesExceptionMessage(t *testing.T) {
	javaPath := findJava25(t)
	jarPath := findAnalyzerJar(t)
	cliPath := buildCoreCLI(t)

	workspace := t.TempDir()
	files := map[string]string{
		"org/springframework/context/annotation/Configuration.java": `package org.springframework.context.annotation;
public @interface Configuration {}
`,
		"org/springframework/context/annotation/Bean.java": `package org.springframework.context.annotation;
public @interface Bean {}
`,
		"com/example/AppConfig.java": `package com.example;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
@Configuration
public class AppConfig {
    @Bean
    MissingRawTypeName missing() { return null; }
}
`,
		"com/example/Caller.java": `package com.example;
public class Caller {
    public void run() {}
}
`,
	}
	for rel, content := range files {
		full := filepath.Join(workspace, rel)
		if err := os.MkdirAll(filepath.Dir(full), 0o755); err != nil {
			t.Fatalf("mkdir %s: %v", full, err)
		}
		if err := os.WriteFile(full, []byte(content), 0o644); err != nil {
			t.Fatalf("write %s: %v", full, err)
		}
	}

	result := runCLI(t, cliPath, t.TempDir(), javaPath, jarPath,
		workspace,
		"--language", "java",
		"--source-root", ".",
		"--analyzer-meta", "classpath=",
		"--analyzer-meta", "javaLanguageLevel=21",
		"--analyzer-meta", "allowIncompleteAnalysis=true",
		"--method", "com.example.Caller#run()",
		"--format", "json",
	)
	if result.exitCode != 0 {
		t.Fatalf("CLI exit = %d, want 0; stderr:\n%s", result.exitCode, result.stderr)
	}

	var doc struct {
		Omissions struct {
			Total int `json:"total"`
			Items []struct {
				Kind    string `json:"kind"`
				Message string `json:"message"`
			} `json:"items"`
		} `json:"omissions"`
	}
	if err := json.Unmarshal([]byte(result.stdout), &doc); err != nil {
		t.Fatalf("json.Unmarshal() error = %v\n%s", err, result.stdout)
	}

	var indexMessages []string
	for _, item := range doc.Omissions.Items {
		if item.Kind == "index" {
			indexMessages = append(indexMessages, item.Message)
		}
	}
	if len(indexMessages) != 1 {
		t.Fatalf("index omissions = %v, want 1 item (full stdout: %s)", indexMessages, result.stdout)
	}
	pattern := regexp.MustCompile(`^failed to index Spring DI metadata \([\w.$]+\)$`)
	if !pattern.MatchString(indexMessages[0]) {
		t.Errorf("omissions.items message = %q, want fixed text and exception class name only", indexMessages[0])
	}
	if strings.Contains(indexMessages[0], "MissingRawTypeName") {
		t.Errorf("omissions.items message = %q, must not leak raw exception message", indexMessages[0])
	}
}
