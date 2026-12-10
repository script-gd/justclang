package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;

/**
 * Target resources and search paths. Paths are absolute. A null resource
 * directory, sysroot, or runtime directory leaves that location unspecified.
 *
 * @param resourceDirectory Clang resource root containing {@code include/}
 * @param sysroot target sysroot, as understood by Clang or the platform linker
 * @param includeDirectories additional ordered system include directories
 * @param libraryDirectories additional ordered linker search directories
 * @param runtimeDirectory optional directory with separately supplied runtime libraries
 * @param hermeticIncludes suppress Clang's automatic system includes and use the
 *                         supplied includes and resource headers
 */
public record Toolchain(
        Path resourceDirectory,
        Path sysroot,
        List<Path> includeDirectories,
        List<Path> libraryDirectories,
        Path runtimeDirectory,
        boolean hermeticIncludes) {

    public Toolchain {
        resourceDirectory = Options.optionalPath(resourceDirectory);
        sysroot = Options.optionalPath(sysroot);
        includeDirectories = Options.paths(includeDirectories);
        libraryDirectories = Options.paths(libraryDirectories);
        runtimeDirectory = Options.optionalPath(runtimeDirectory);
    }

    public Toolchain(Path resourceDirectory, Path sysroot) {
        this(resourceDirectory, sysroot, List.of(), List.of(), null, false);
    }
}
