package rs117.hd.resourcepacks;

import com.google.gson.Gson;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import rs117.hd.resourcepacks.impl.FileResourcePack;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PackOverlayBuilderTest {
	@Rule
	public TemporaryFolder temporaryFolder = new TemporaryFolder();

	@Test
	public void skipsABrokenEnvironmentFileAndKeepsTheRest() throws Exception {
		Path packRoot = temporaryFolder.newFolder("packs").toPath();
		Path broken = packRoot.resolve("broken");
		Path good = packRoot.resolve("good");
		Files.createDirectories(broken);
		Files.createDirectories(good.resolve("environments"));
		Files.write(broken.resolve("environments.json"), "{not json".getBytes(StandardCharsets.UTF_8));
		Files.write(
			good.resolve("environments").resolve("test.json"),
			"[{\"key\":\"TESTPACK_ENV\",\"area\":\"TESTPACK_AREA\",\"fogDepth\":9}]".getBytes(StandardCharsets.UTF_8)
		);

		ResourcePackManager manager = mock(ResourcePackManager.class);
		when(manager.getPackDirectory()).thenReturn(packRoot.toFile());
		when(manager.getEnabledPacks()).thenReturn(List.of(new FileResourcePack(broken.toFile()), new FileResourcePack(good.toFile())));
		when(manager.isCategoryEnabled(any(), anyString())).thenReturn(true);
		when(manager.collectDisabledShipped()).thenReturn(Map.of());

		PackOverlayBuilder builder = new PackOverlayBuilder();
		set(builder, "gson", new Gson());
		set(builder, "resourcePackManager", manager);

		PackOverlayBuilder.BuildResult result = builder.build(true);
		assertNotNull(result.overlay);
		String environments = Files.readString(Path.of(result.overlay, "environments.json"));
		assertTrue(environments.contains("TESTPACK_ENV"));
		assertTrue(environments.contains("OVERWORLD"));
		assertFalse(environments.contains("{not json"));
	}

	@Test
	public void skipsEnvironmentJsonWithAMissingComma() throws Exception {
		Path packRoot = temporaryFolder.newFolder("packs").toPath();
		Path broken = packRoot.resolve("broken");
		Path good = packRoot.resolve("good");
		Files.createDirectories(broken);
		Files.createDirectories(good.resolve("environments"));
		Files.write(
			broken.resolve("environments.json"),
			("[\n  { \"area\": \"BROKEN_VARROCK\" \"fogDepth\": 20 },\n  { \"area\": \"BROKEN_FALADOR\", \"fogDepth\": 30 }\n]").getBytes(StandardCharsets.UTF_8)
		);
		Files.write(
			good.resolve("environments").resolve("test.json"),
			"[{\"key\":\"TESTPACK_ENV\",\"area\":\"TESTPACK_AREA\",\"fogDepth\":9}]".getBytes(StandardCharsets.UTF_8)
		);

		ResourcePackManager manager = mock(ResourcePackManager.class);
		when(manager.getPackDirectory()).thenReturn(packRoot.toFile());
		when(manager.getEnabledPacks()).thenReturn(List.of(new FileResourcePack(broken.toFile()), new FileResourcePack(good.toFile())));
		when(manager.isCategoryEnabled(any(), anyString())).thenReturn(true);
		when(manager.collectDisabledShipped()).thenReturn(Map.of());

		PackOverlayBuilder builder = new PackOverlayBuilder();
		set(builder, "gson", new Gson());
		set(builder, "resourcePackManager", manager);

		PackOverlayBuilder.BuildResult result = builder.build(true);
		assertNotNull(result.overlay);
		String environments = Files.readString(Path.of(result.overlay, "environments.json"));
		assertTrue(environments.contains("TESTPACK_ENV"));
		assertTrue(environments.contains("OVERWORLD"));
		assertFalse(environments.contains("BROKEN_VARROCK"));
		assertFalse(environments.contains("BROKEN_FALADOR"));
		assertTrue(new Gson().fromJson(environments, com.google.gson.JsonElement.class).isJsonArray());
	}

	private static void set(Object target, String field, Object value) throws Exception {
		Field declared = target.getClass().getDeclaredField(field);
		declared.setAccessible(true);
		declared.set(target, value);
	}
}
