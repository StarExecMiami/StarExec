package org.starexec.servlets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

/** Where UploadConfiguration writes a configuration file: only directly inside the solver's bin. */
public class UploadConfigurationPathTest {
    private static final String SOLVER = "/data/solvers/6/cvc5/20261018-10.00.00.000/";
    private static final Path BIN = Paths.get(SOLVER, "bin");

    @Test
    public void aPlainNameIsWrittenInsideBinWithTheRunPrefix() {
        assertEquals(BIN.resolve("starexec_run_default"), UploadConfiguration.configPathInBin(SOLVER, "default"));
    }

    @Test
    public void aNameThatAlreadyHasThePrefixKeepsIt() {
        assertEquals(
                BIN.resolve("starexec_run_fast"), UploadConfiguration.configPathInBin(SOLVER, "starexec_run_fast"));
    }

    @Test
    public void aSolverPathWithoutATrailingSeparatorResolvesTheSame() {
        assertEquals(
                BIN.resolve("starexec_run_default"),
                UploadConfiguration.configPathInBin(SOLVER.substring(0, SOLVER.length() - 1), "default"));
    }

    @Test
    public void dotsAfterThePrefixAreAnOrdinaryFileName() {
        assertEquals(BIN.resolve("starexec_run_.."), UploadConfiguration.configPathInBin(SOLVER, ".."));
    }

    @Test
    public void aNameThatClimbsOutOfBinIsRefused() {
        assertNull(UploadConfiguration.configPathInBin(SOLVER, "x/../../../escaped"));
    }

    @Test
    public void aNameThatReachesASiblingDirectoryIsRefused() {
        assertNull(UploadConfiguration.configPathInBin(SOLVER, "x/../../src/starexec_run_default"));
    }

    @Test
    public void aNameThatPointsIntoASubdirectoryOfBinIsRefused() {
        assertNull(UploadConfiguration.configPathInBin(SOLVER, "sub/starexec_run_default"));
    }

    @Test
    public void aMissingNameOrSolverPathIsRefused() {
        assertNull(UploadConfiguration.configPathInBin(SOLVER, null));
        assertNull(UploadConfiguration.configPathInBin(null, "default"));
        assertNull(UploadConfiguration.configPathInBin(SOLVER, ""));
    }
}
