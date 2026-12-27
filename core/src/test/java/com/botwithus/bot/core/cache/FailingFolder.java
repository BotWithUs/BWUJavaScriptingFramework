package com.botwithus.bot.core.cache;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Path;
import java.nio.file.spi.FileSystemProvider;
import java.util.Iterator;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A folder whose listing fails part-way, as when a network share drops. No real folder
 * can be made to do that on demand, so this one belongs to a mocked file system.
 */
final class FailingFolder {

    private FailingFolder() {
    }

    /** A folder that lists {@code first} and then fails. */
    static Path listing(Path... first) throws IOException {
        Path folder = mock(Path.class);
        FileSystem fileSystem = mock(FileSystem.class);
        FileSystemProvider provider = mock(FileSystemProvider.class);
        DirectoryStream<Path> entries = new Entries(List.of(first).iterator());
        when(folder.getFileSystem()).thenReturn(fileSystem);
        when(fileSystem.provider()).thenReturn(provider);
        when(provider.newDirectoryStream(any(), any())).thenReturn(entries);
        return folder;
    }

    private record Entries(Iterator<Path> first) implements DirectoryStream<Path>, Iterator<Path> {

        @Override
        public Iterator<Path> iterator() {
            return this;
        }

        @Override
        public boolean hasNext() {
            if (first.hasNext()) {
                return true;
            }
            throw new DirectoryIteratorException(new IOException("the share went away"));
        }

        @Override
        public Path next() {
            return first.next();
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    }
}
