package com.willow.domain.port.out;

import com.willow.domain.model.SecurityFinding;

import java.nio.file.Path;
import java.util.List;

/**
 * Hexagonal outbound port for executing open-source security scanners on materialized files.
 */
public interface SecurityScannerPort {

    List<SecurityFinding> scanDirectory(Path targetDir);
}
