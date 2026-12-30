package rs117.hd.model;

import com.google.common.collect.MapMaker;
import java.lang.ref.WeakReference;
import java.util.Map;
import javax.annotation.Nullable;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import net.runelite.api.Model;

/**
 * Models which other plugins asked, through the API, to be drawn with an object's model override, or unlit.
 * Meant for models drawn through a RuneLiteObject, which carries no object ID of its own.
 * Read from render threads. Keys are weak identity keys, so models a plugin forgets to clear aren't kept alive.
 */
@Singleton
public class PluginModelRegistry {
	@RequiredArgsConstructor
	private static final class Entry {
		final String owner;
		final int objectId;
		final boolean unlit;
		// Weak, since the UV model is usually also a key in the map
		@Nullable
		final WeakReference<Model> uvModel;
		// Smooth vertex normals { x, y, z } for a model without its own
		@Nullable
		final int[][] normals;
	}

	private final Map<Model, Entry> entries = new MapMaker().weakKeys().makeMap();

	/**
	 * Returns the object ID a plugin assigned to the model, or -1 if none.
	 */
	public int getObjectId(Model model) {
		if (entries.isEmpty())
			return -1;
		var entry = entries.get(model);
		return entry == null ? -1 : entry.objectId;
	}

	/**
	 * Returns whether a plugin asked for the model to be drawn in its own colors, without lighting or shadows.
	 */
	public boolean isUnlit(Model model) {
		if (entries.isEmpty())
			return false;
		var entry = entries.get(model);
		return entry != null && entry.unlit;
	}

	/**
	 * Returns smooth vertex normals { x, y, z } worked out for a model registered without its own, or null.
	 */
	@Nullable
	public int[][] getNormals(Model model) {
		if (entries.isEmpty())
			return null;
		var entry = entries.get(model);
		return entry == null ? null : entry.normals;
	}

	/**
	 * Returns the model to generate UVs from: the at-rest model a plugin supplied, or else the model itself.
	 */
	public Model getUvModel(Model model) {
		if (entries.isEmpty())
			return model;
		var entry = entries.get(model);
		Model uvModel = entry == null || entry.uvModel == null ? null : entry.uvModel.get();
		return uvModel == null ? model : uvModel;
	}

	/**
	 * Assigns the models an object ID on behalf of an owner, replacing any earlier assignment, or with -1 clears
	 * the owner's own assignments. The optional UV model is the same model at rest, with the same vertices and faces,
	 * so textures stay in place on posed models.
	 */
	public void setObjectId(String owner, Model[] models, int objectId, @Nullable Model uvModel) {
		var uvModelRef = uvModel == null ? null : new WeakReference<>(uvModel);
		for (Model model : models) {
			if (model == null)
				continue;

			if (objectId == -1) {
				remove(owner, model);
				continue;
			}

			// UVs can only be taken from a model with matching vertices and faces
			boolean matches = uvModel != null &&
				uvModel.getVerticesCount() == model.getVerticesCount() &&
				uvModel.getFaceCount() == model.getFaceCount();
			// Models lit through RuneLite's API carry no vertex normals
			int[][] normals = model.getVertexNormalsX() == null ? smoothNormals(model) : null;
			entries.put(model, new Entry(owner, objectId, false, matches ? uvModelRef : null, normals));
		}
	}

	/**
	 * Makes the models unlit on behalf of an owner, replacing any earlier assignment, or clears the owner's own
	 * assignments.
	 */
	public void setUnlit(String owner, Model[] models, boolean unlit) {
		for (Model model : models) {
			if (model == null)
				continue;
			if (unlit) {
				entries.put(model, new Entry(owner, -1, true, null, null));
			} else {
				remove(owner, model);
			}
		}
	}

	private void remove(String owner, Model model) {
		var entry = entries.get(model);
		if (entry != null && entry.owner.equals(owner))
			entries.remove(model, entry);
	}

	/**
	 * Clears every assignment made by an owner.
	 */
	public void clear(String owner) {
		entries.values().removeIf(entry -> entry.owner.equals(owner));
	}

	public void clear() {
		entries.clear();
	}

	/**
	 * Each vertex's normal as the sum of its faces' unit normals, scaled to 2048 like SceneUploader's face normals.
	 * Faces collapsed to a point add nothing.
	 */
	private static int[][] smoothNormals(Model model) {
		final float[] x = model.getVerticesX();
		final float[] y = model.getVerticesY();
		final float[] z = model.getVerticesZ();
		final int[] a = model.getFaceIndices1();
		final int[] b = model.getFaceIndices2();
		final int[] c = model.getFaceIndices3();
		int vertexCount = model.getVerticesCount();
		float[] sum = new float[vertexCount * 3];
		for (int f = 0; f < model.getFaceCount(); f++) {
			float e0x = x[b[f]] - x[a[f]], e0y = y[b[f]] - y[a[f]], e0z = z[b[f]] - z[a[f]];
			float e1x = x[c[f]] - x[a[f]], e1y = y[c[f]] - y[a[f]], e1z = z[c[f]] - z[a[f]];
			float nx = e0y * e1z - e0z * e1y;
			float ny = e0z * e1x - e0x * e1z;
			float nz = e0x * e1y - e0y * e1x;
			float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
			if (length == 0)
				continue;
			for (int v : new int[] { a[f], b[f], c[f] }) {
				sum[v * 3] += nx / length;
				sum[v * 3 + 1] += ny / length;
				sum[v * 3 + 2] += nz / length;
			}
		}
		int[][] normals = new int[3][vertexCount];
		for (int v = 0; v < vertexCount; v++) {
			float length = (float) Math.sqrt(sum[v * 3] * sum[v * 3] + sum[v * 3 + 1] * sum[v * 3 + 1] + sum[v * 3 + 2] * sum[v * 3 + 2]);
			if (length == 0)
				continue;
			for (int i = 0; i < 3; i++)
				normals[i][v] = (int) (sum[v * 3 + i] / length * 2048);
		}
		return normals;
	}
}
