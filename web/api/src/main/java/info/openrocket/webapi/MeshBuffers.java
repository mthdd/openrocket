package info.openrocket.webapi;

import info.openrocket.core.rocketcomponent.Rocket;
import info.openrocket.core.rocketcomponent.RocketComponent;
import info.openrocket.swing.gui.figure3d.geometry.IntList;
import info.openrocket.swing.gui.figure3d.geometry.Mesh;
import info.openrocket.swing.gui.figure3d.geometry.RocketMeshBuilder;
import info.openrocket.swing.gui.figure3d.geometry.RocketSceneSnapshot;
import info.openrocket.swing.gui.figure3d.geometry.Vertex;
import info.openrocket.swing.gui.figure3d.scene.properties.RenderingConfiguration;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Triangle data of a design flattened into typed arrays, ready to hand to WebGL.
 *
 * @param positions world-space vertex positions, three floats per vertex, in renderer scene units
 * @param normals   world-space unit normals, three floats per vertex
 * @param indices   triangle indices into {@code positions}, three per triangle
 * @param boundsMin lower corner of the world bounds, three floats, scene units
 * @param boundsMax upper corner of the world bounds, three floats, scene units
 */
public record MeshBuffers(float[] positions, float[] normals, int[] indices, float[] boundsMin, float[] boundsMax) {

	private static final Comparator<RocketSceneSnapshot.ComponentInstance> BY_TREE_POSITION =
			Comparator.comparing(instance -> treePosition(instance.component()));

	private static final Comparator<RocketSceneSnapshot.MotorInstance> BY_MOUNT_TREE_POSITION =
			Comparator.comparing(instance -> treePosition(instance.mountForSelectionGrouping()));

	public static MeshBuffers from(Rocket rocket) {
		RocketSceneSnapshot snapshot = RocketMeshBuilder.buildSnapshot(rocket, new RenderingConfiguration());

		// The snapshot hands out instances in hash-map order, which for the same file differs between
		// loads; without this the byte sequence of an unchanged design is not reproducible.
		List<RocketSceneSnapshot.ComponentInstance> components =
				new ArrayList<>(snapshot.getComponentInstances());
		List<RocketSceneSnapshot.MotorInstance> motors = new ArrayList<>(snapshot.getMotorInstances());
		components.sort(BY_TREE_POSITION);
		motors.sort(BY_MOUNT_TREE_POSITION);

		Vector3f min = new Vector3f(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
		Vector3f max = new Vector3f(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
		int vertexCount = 0;
		int indexCount = 0;
		for (RocketSceneSnapshot.ComponentInstance instance : components) {
			vertexCount += instance.mesh().getVertices().size();
			indexCount += instance.mesh().getIndices().size();
		}
		for (RocketSceneSnapshot.MotorInstance instance : motors) {
			vertexCount += instance.motorMesh().getVertices().size();
			indexCount += instance.motorMesh().getIndices().size();
		}

		float[] positions = new float[vertexCount * 3];
		float[] normals = new float[vertexCount * 3];
		int[] indices = new int[indexCount];
		int vertexOffset = 0;
		int indexOffset = 0;

		for (RocketSceneSnapshot.ComponentInstance instance : components) {
			vertexOffset = append(positions, normals, indices, vertexOffset, indexOffset, instance.mesh(),
					instance.modelMatrix(), min, max);
			indexOffset += instance.mesh().getIndices().size();
		}
		for (RocketSceneSnapshot.MotorInstance instance : motors) {
			vertexOffset = append(positions, normals, indices, vertexOffset, indexOffset, instance.motorMesh(),
					instance.modelMatrix(), min, max);
			indexOffset += instance.motorMesh().getIndices().size();
		}

		return new MeshBuffers(positions, normals, indices,
				new float[] { min.x, min.y, min.z }, new float[] { max.x, max.y, max.z });
	}

	/**
	 * Appends one instance, transforming by its model matrix, and returns the new vertex cursor.
	 * Bounds are accumulated here as a side effect of the same pass.
	 */
	private static int append(float[] positions, float[] normals, int[] indices, int vertexOffset, int indexOffset,
			Mesh mesh, Matrix4f modelMatrix, Vector3f min, Vector3f max) {
		int baseVertex = vertexOffset;
		for (Vertex vertex : mesh.getVertices()) {
			Vector3f position = modelMatrix.transformPosition(new Vector3f(vertex.position));
			positions[vertexOffset * 3] = position.x;
			positions[vertexOffset * 3 + 1] = position.y;
			positions[vertexOffset * 3 + 2] = position.z;
			Vector3f normal = modelMatrix.transformDirection(new Vector3f(vertex.normal)).normalize();
			normals[vertexOffset * 3] = normal.x;
			normals[vertexOffset * 3 + 1] = normal.y;
			normals[vertexOffset * 3 + 2] = normal.z;
			min.min(position);
			max.max(position);
			vertexOffset++;
		}

		int cursor = indexOffset;
		IntList meshIndices = mesh.getIndices();
		for (int i = 0; i < meshIndices.size(); i++) {
			indices[cursor++] = baseVertex + meshIndices.get(i);
		}
		return vertexOffset;
	}

	/**
	 * Child indices from the root down, so components are ordered the way the tree is read rather
	 * than by their GUIDs, which a file may not carry and which therefore change on every load.
	 */
	private static String treePosition(RocketComponent component) {
		List<RocketComponent> chain = new ArrayList<>();
		for (RocketComponent current = component; current != null; current = current.getParent()) {
			chain.add(current);
		}

		StringBuilder position = new StringBuilder();
		for (int i = chain.size() - 1; i > 0; i--) {
			// Padded so that a tenth child does not sort before a second one.
			position.append(String.format(java.util.Locale.US, "%03d.", chain.get(i).getChildPosition(chain.get(i - 1))));
		}
		return position.append(component.getName()).toString();
	}
}
