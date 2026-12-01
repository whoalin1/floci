package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class Ec2ExternalImageCatalogTest {
    @TempDir
    Path directory;

    @Test
    void externalCatalogSelectsLocalSystemdImageWithoutChangingBundledCatalog() throws Exception {
        Path catalog = directory.resolve("images.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-worker
                    aliases: [ami-worker-alias]
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                """);
        Ec2ImageCatalog external = new Ec2ImageCatalog(catalog);
        assertEquals("example/worker:1", external.findByIdOrAlias("ami-worker-alias").orElseThrow().dockerImage);
        assertEquals("systemd", external.findByIdOrAlias("ami-local-worker").orElseThrow().guestRuntime);
        assertEquals("example/base:1", external.defaultDockerImage());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-amazonlinux2023").isPresent());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-local-worker").isEmpty());
    }

    @Test
    void overlayReplacesAndAppendsImagesAndOverridesDefault() throws Exception {
        Path base = directory.resolve("base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-base
                    aliases: [ami-old-alias]
                    dockerImage: example/old:1
                    name: old
                    description: old image
                    architecture: x86_64
                    creationDate: '2025-01-01T00:00:00.000Z'
                  - imageId: ami-other
                    aliases: [ami-other-alias]
                    dockerImage: example/other:1
                    name: other
                    description: other image
                    architecture: arm64
                    creationDate: '2025-01-02T00:00:00.000Z'
                """);
        Path overlay = directory.resolve("overlay.yaml");
        Files.writeString(overlay, """
                defaultDockerImage: example/overlay-default:1
                images:
                  - imageId: ami-base
                    aliases: [ami-new-alias]
                    dockerImage: example/new:1
                    name: new
                    description: replacement image
                    architecture: x86_64
                    creationDate: '2025-01-03T00:00:00.000Z'
                  - imageId: ami-extra
                    dockerImage: example/extra:1
                    name: extra
                    description: appended image
                    architecture: arm64
                    creationDate: '2025-01-04T00:00:00.000Z'
                """);

        Ec2ImageCatalog catalog = new Ec2ImageCatalog(base, overlay);

        assertEquals("example/overlay-default:1", catalog.defaultDockerImage());
        assertEquals("example/new:1", catalog.findByIdOrAlias("ami-base").orElseThrow().dockerImage);
        assertTrue(catalog.findByIdOrAlias("ami-new-alias").isPresent());
        assertTrue(catalog.findByIdOrAlias("ami-old-alias").isEmpty());
        assertTrue(catalog.findByIdOrAlias("ami-extra").isPresent());
        assertTrue(catalog.findByIdOrAlias("ami-other").isPresent());
    }

    @Test
    void overlayWithoutDefaultKeepsBaseDefault() throws Exception {
        Path base = directory.resolve("base-default.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-base
                    dockerImage: example/base-image:1
                    name: base
                    description: base image
                    architecture: x86_64
                    creationDate: '2025-01-01T00:00:00.000Z'
                """);
        Path overlay = directory.resolve("overlay-no-default.yaml");
        Files.writeString(overlay, "images: []\n");

        assertEquals("example/base:1", new Ec2ImageCatalog(base, overlay).defaultDockerImage());
    }

    @Test
    void overlayAliasCollisionFailsValidation() throws Exception {
        Path base = directory.resolve("base-collision.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-base
                    aliases: [ami-shared]
                    dockerImage: example/base-image:1
                    name: base
                    description: base image
                    architecture: x86_64
                    creationDate: '2025-01-01T00:00:00.000Z'
                """);
        Path overlay = directory.resolve("overlay-collision.yaml");
        Files.writeString(overlay, """
                images:
                  - imageId: ami-extra
                    aliases: [ami-shared]
                    dockerImage: example/extra:1
                    name: extra
                    description: colliding image
                    architecture: arm64
                    creationDate: '2025-01-02T00:00:00.000Z'
                """);

        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(base, overlay).images());
    }

    @Test
    void i386CatalogImageLaunchesOnTheLinux386Platform() throws Exception {
        Path catalog = directory.resolve("i386.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-i386
                    dockerImage: i386/alpine:3
                    name: local-i386
                    description: local i386
                    architecture: i386
                    creationDate: 2025-11-05T00:00:00.000Z
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));
        assertEquals("linux/386", resolver.resolveImage("ami-local-i386").dockerPlatform());
    }

    @Test
    void kubeletRegistrationIsAnExplicitImageCapability() {
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(Path.of("src/test/resources/ec2/kubelet-image-catalog.yaml"));
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-worker").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-alias").orElseThrow().kubeletRegistersNode);
        assertNull(catalog.findByIdOrAlias("ami-systemd-guest").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.FALSE, catalog.findByIdOrAlias("ami-simulated-worker").orElseThrow().kubeletRegistersNode);
        assertTrue(new Ec2ImageCatalog().images().stream().noneMatch(image -> Boolean.TRUE.equals(image.kubeletRegistersNode)));
    }

    @Test
    void missingOrInvalidFileFailsInsteadOfSilentlyUsingBundledImages() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(directory.resolve("missing.yaml")).images());
        Path invalid = directory.resolve("invalid.yaml");
        Files.writeString(invalid, "images: [not-valid");
        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(invalid).images());
    }
}
