package info.openrocket.webapi;

import info.openrocket.core.motor.Motor;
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
 * <p>The arrays hold one concatenated buffer, so a client that wants to draw or highlight one
 * component on its own needs {@link #parts()} to know which slice belongs to which component. The
 * order of the parts is the order of the data, which is the order of the component tree — see
 * {@link #treePosition}.</p>
 *
 * @param positions world-space vertex positions, three floats per vertex, in renderer scene units
 * @param normals   world-space unit normals, three floats per vertex
 * @param indices   triangle indices into {@code positions}, three per triangle
 * @param boundsMin lower corner of the world bounds, three floats, scene units
 * @param boundsMax upper corner of the world bounds, three floats, scene units
 * @param parts     one entry per rendered instance, in the order the data was appended
 */
public record MeshBuffers(float[] positions, float[] normals, int[] indices, float[] boundsMin, float[] boundsMax,
		List<Part> parts) {

	/**
	 * The slice of the buffers belonging to one instance.
	 *
	 * @param id      path of child indices from the rocket root, {@code ""} for the root itself; a motor
	 *                hangs under its mount with a {@code motor} last element
	 * @param name    component name, or the motor designation
	 * @param type    simple class name of the component, or {@code Motor}
	 * @param vertexStart first vertex index of this instance in {@code positions}
	 * @param vertexEnd   one past the last vertex index
	 * @param indexStart  first index of this instance in {@code indices}
	 * @param indexEnd    one past the last index
	 */
	public record Part(String id, String name, String type, int vertexStart, int vertexEnd, int indexStart,
			int indexEnd) {
	}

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
		List<Part> parts = new ArrayList<>(components.size() + motors.size());
		int vertexOffset = 0;
		int indexOffset = 0;

		for (RocketSceneSnapshot.ComponentInstance instance : components) {
			int meshIndexCount = instance.mesh().getIndices().size();
			int vertexStart = vertexOffset;
			vertexOffset = append(positions, normals, indices, vertexOffset, indexOffset, instance.mesh(),
					instance.modelMatrix(), min, max);
			parts.add(new Part(treeId(instance.component()), instance.component().getName(),
					instance.component().getClass().getSimpleName(), vertexStart, vertexOffset, indexOffset,
					indexOffset + meshIndexCount));
			indexOffset += meshIndexCount;
		}
		for (RocketSceneSnapshot.MotorInstance instance : motors) {
			int meshIndexCount = instance.motorMesh().getIndices().size();
			int vertexStart = vertexOffset;
			vertexOffset = append(positions, normals, indices, vertexOffset, indexOffset, instance.motorMesh(),
					instance.modelMatrix(), min, max);
			// The motor is not a component of the tree, but the 3D view groups it with its mount for
			// selection, so the identifier follows the mount.
			parts.add(new Part(treeId(instance.mountForSelectionGrouping()) + "/motor",
					designation(instance), "Motor", vertexStart, vertexOffset, indexOffset,
					indexOffset + meshIndexCount));
			indexOffset += meshIndexCount;
		}

		return new MeshBuffers(positions, normals, indices,
				new float[] { min.x, min.y, min.z }, new float[] { max.x, max.y, max.z }, parts);
	}

	private static String designation(RocketSceneSnapshot.MotorInstance instance) {
		Motor motor = instance.motor();
		if (motor == null) {
			return "Motor";
		}
		String designation = motor.getDesignation();
		return designation == null || designation.isBlank() ? motor.getClass().getSimpleName() : designation;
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

	/**
	 * Identifier of a component within one design: the child positions from the rocket root joined by
	 * slashes, so the first child of the rocket is {@code 0} and its second child is {@code 0/1}. The
	 * rocket itself is the empty string. Positions rather than GUIDs because a file need not carry
	 * GUIDs, and the tree the desktop shows is ordered by these positions.
	 */
	public static String treeId(RocketComponent component) {
		List<RocketComponent> chain = new ArrayList<>();
		for (RocketComponent current = component; current != null && current.getParent() != null;
				current = current.getParent()) {
			chain.add(current);
		}

		StringBuilder id = new StringBuilder();
		for (int i = chain.size() - 1; i >= 0; i--) {
			if (id.length() > 0) {
				id.append('/');
			}
			RocketComponent child = chain.get(i);
			id.append(child.getParent().getChildPosition(child));
		}
		return id.toString();
	}
}
