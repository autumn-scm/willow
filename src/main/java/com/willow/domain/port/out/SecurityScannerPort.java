package com.willow.domain.port.out;

import com.willow.domain.model.SecurityFinding;

import java.nio.file.Path;
import java.util.List;

/**
 * Hexagonal outbound port for executing open-source security scanners on materialized files.
 */
public interface SecurityScannerPort {

    List<SecurityFinding> scanDirectory(Path targetDir);

    default ScanResult scanDirectoryWithDiagnostics(Path targetDir) {
        return new ScanResult(scanDirectory(targetDir), List.of());
    }

    record ScanResult(List<SecurityFinding> findings, List<String> errors) {
        public ScanResult {
            findings = findings == null ? List.of() : List.copyOf(findings);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }
}
