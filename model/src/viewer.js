import * as THREE from "three";
import { OrbitControls } from "three/addons/controls/OrbitControls.js";
import { GLTFLoader } from "three/addons/loaders/GLTFLoader.js";

const viewport = document.querySelector("#viewport");
const statusText = document.querySelector("#status");
const revisionText = document.querySelector("#revision");
const errorText = document.querySelector("#error");
const emptyText = document.querySelector("#empty");
const partList = document.querySelector("#parts");
const fitButton = document.querySelector("#fit");

function startViewer() {
  const renderer = new THREE.WebGLRenderer({ antialias: true });
  renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));
  renderer.outputColorSpace = THREE.SRGBColorSpace;
  renderer.toneMapping = THREE.ACESFilmicToneMapping;
  viewport.prepend(renderer.domElement);

  const scene = new THREE.Scene();
  scene.background = new THREE.Color("#edf1f5");
  // glTF is Y-up; keep the exporter's complete root transform intact rather
  // than rotating individual parts or assuming the CAD source's Z-up frame.
  const camera = new THREE.PerspectiveCamera(40, 1, 0.00001, 1000);
  camera.position.set(1, 0.8, 1);
  const controls = new OrbitControls(camera, renderer.domElement);
  controls.enableDamping = true;
  controls.dampingFactor = 0.08;
  scene.add(new THREE.AmbientLight(0xffffff, 2.2));
  const key = new THREE.DirectionalLight(0xffffff, 3);
  key.position.set(3, 5, 4);
  scene.add(key);
  const fill = new THREE.DirectionalLight(0xd7e7ff, 1.8);
  fill.position.set(-3, 2, -4);
  scene.add(fill);

  const loader = new GLTFLoader();
  const visibility = new Map();
  let model = null;
  let grid = null;
  let bounds = null;
  let loadedRevision = null;
  let loadingRevision = null;
  let loadError = null;
  let connectionError = null;
  let latestStatus = { building: true, revision: 0, error: null };
  let polling = false;

  function updateStatus() {
    errorText.textContent =
      connectionError || latestStatus.error || loadError || "";
    if (connectionError) statusText.textContent = "Viewer server unavailable";
    else if (latestStatus.building) statusText.textContent = "Export in progress...";
    else if (latestStatus.error) statusText.textContent = "Preview needs an update";
    else if (loadingRevision !== null)
      statusText.textContent = "Loading model...";
    else if (loadError) statusText.textContent = "Model could not be loaded";
    else
      statusText.textContent = model
        ? "Model ready"
        : "Waiting for a model export...";
    revisionText.textContent =
      loadedRevision === null
        ? "No model loaded"
        : `Showing revision ${loadedRevision}`;
    emptyText.hidden = model !== null;
    emptyText.textContent = errorText.textContent
      ? "No model available yet. See the error in the sidebar."
      : latestStatus.building
        ? "Exporting the first model..."
        : "Waiting for a model export...";
  }

  function disposeObject(object) {
    const geometries = new Set();
    const materials = new Set();
    const textures = new Set();
    object.traverse((node) => {
      if (node.geometry) geometries.add(node.geometry);
      if (node.material) {
        for (const material of Array.isArray(node.material)
          ? node.material
          : [node.material]) {
          materials.add(material);
          for (const value of Object.values(material)) {
            if (value?.isTexture) textures.add(value);
          }
        }
      }
    });
    for (const texture of textures) {
      // GLTFLoader can use ImageBitmap, whose CPU storage dispose() doesn't free.
      const image = texture.source?.data;
      if (typeof image?.close === "function") image.close();
      texture.dispose();
    }
    for (const material of materials) material.dispose();
    for (const geometry of geometries) geometry.dispose();
  }

  function configureScale() {
    const sphere = bounds.getBoundingSphere(new THREE.Sphere());
    const radius = Math.max(sphere.radius, Number.EPSILON);
    controls.minDistance = radius * 0.02;
    controls.maxDistance = radius * 100;
    camera.near = radius / 100;
    camera.far = Math.max(
      radius * 1000,
      camera.position.distanceTo(sphere.center) + radius * 100,
    );
    camera.updateProjectionMatrix();
    if (grid) {
      scene.remove(grid);
      disposeObject(grid);
    }
    grid = new THREE.GridHelper(radius * 4, 20, 0xb4c2cf, 0xd6dfe7);
    grid.position.set(
      sphere.center.x,
      bounds.min.y - radius * 0.015,
      sphere.center.z,
    );
    scene.add(grid);
  }

  function fitView() {
    if (!bounds) return;
    const sphere = bounds.getBoundingSphere(new THREE.Sphere());
    const verticalHalfFov = THREE.MathUtils.degToRad(camera.fov / 2);
    const horizontalHalfFov = Math.atan(
      Math.tan(verticalHalfFov) * camera.aspect,
    );
    const distance =
      (sphere.radius / Math.sin(Math.min(verticalHalfFov, horizontalHalfFov))) *
      1.15;
    const direction = camera.position.clone().sub(controls.target).normalize();
    if (direction.lengthSq() === 0) direction.set(1, 0.8, 1).normalize();
    controls.target.copy(sphere.center);
    camera.position.copy(sphere.center).addScaledVector(direction, distance);
    camera.updateProjectionMatrix();
    controls.update();
  }
  fitButton.addEventListener("click", fitView);

  function populateParts(root) {
    // Strip single-child assembly wrappers, then expose named part subtrees.
    // Visibility operates on the loaded Object3D itself, never on a proxy mesh.
    const meshCounts = new Map();
    function countMeshes(node) {
      const count =
        (node.isMesh ? 1 : 0) +
        node.children.reduce((sum, child) => sum + countMeshes(child), 0);
      meshCounts.set(node, count);
      return count;
    }
    countMeshes(root);
    const meshChildren = (node) =>
      node.children.filter((child) => meshCounts.get(child) > 0);
    let container = root;
    while (!container.isMesh && meshChildren(container).length === 1) {
      container = meshChildren(container)[0];
    }
    const parts = [];
    function collect(node) {
      if (!meshCounts.get(node)) return;
      if (node.name || node.isMesh) parts.push(node);
      else node.children.forEach(collect);
    }
    if (container.isMesh) parts.push(container);
    else meshChildren(container).forEach(collect);
    const occurrences = new Map();
    const fragment = document.createDocumentFragment();
    for (const [index, part] of parts.entries()) {
      const name = part.name || `Part ${index + 1}`;
      const occurrence = (occurrences.get(name) || 0) + 1;
      occurrences.set(name, occurrence);
      const id = JSON.stringify([name, occurrence]);
      part.visible = visibility.get(id) ?? true;
      const label = document.createElement("label");
      label.className = "part";
      const checkbox = document.createElement("input");
      checkbox.type = "checkbox";
      checkbox.checked = part.visible;
      checkbox.addEventListener("change", () => {
        part.visible = checkbox.checked;
        visibility.set(id, checkbox.checked);
      });
      const text = document.createElement("span");
      text.textContent = occurrence > 1 ? `${name} (${occurrence})` : name;
      label.append(checkbox, text);
      fragment.append(label);
    }
    partList.replaceChildren(fragment);
  }

  async function loadRevision(revision) {
    loadingRevision = revision;
    loadError = null;
    updateStatus();
    let replacement = null;
    try {
      const gltf = await loader.loadAsync(
        `/model.glb?revision=${encodeURIComponent(revision)}`,
      );
      replacement = gltf.scene;
      // The CAD export has colours but no metal values. The glTF default
      // makes these surfaces metal, so they do not use the diffuse lights.
      replacement.traverse((node) => {
        if (!node.isMesh) return;
        for (const material of Array.isArray(node.material)
          ? node.material
          : [node.material]) {
          if (!material.isMeshStandardMaterial) continue;
          const index = gltf.parser.associations.get(material)?.materials;
          const surface =
            gltf.parser.json.materials?.[index]?.pbrMetallicRoughness;
          if (
            surface?.metallicFactor === undefined &&
            !surface?.metallicRoughnessTexture
          ) {
            material.metalness = 0;
          }
        }
      });
      replacement.updateMatrixWorld(true);
      const nextBounds = new THREE.Box3().setFromObject(replacement);
      if (
        nextBounds.isEmpty() ||
        !Number.isFinite(
          nextBounds.getBoundingSphere(new THREE.Sphere()).radius,
        )
      ) {
        throw new Error("The exported model contains no finite geometry.");
      }
      // Keep the existing scene visible throughout fetch and parse. Swap only
      // once the replacement is complete, retaining camera and orbit target.
      const previous = model;
      const firstLoad = previous === null;
      scene.add(replacement);
      model = replacement;
      bounds = nextBounds;
      populateParts(model);
      configureScale();
      if (firstLoad) fitView();
      if (previous) {
        scene.remove(previous);
        disposeObject(previous);
      }
      loadedRevision = revision;
      fitButton.disabled = false;
      replacement = null;
    } catch (error) {
      if (replacement && replacement !== model) disposeObject(replacement);
      loadError = `Unable to load revision ${revision}: ${error.message || String(error)}`;
    } finally {
      loadingRevision = null;
      updateStatus();
    }
  }

  async function pollStatus() {
    if (polling) return;
    polling = true;
    try {
      const response = await fetch("/api/status", { cache: "no-store" });
      if (!response.ok)
        throw new Error(`Status request failed (HTTP ${response.status}).`);
      latestStatus = await response.json();
      connectionError = null;
      if (
        latestStatus.revision > 0 &&
        latestStatus.revision !== loadedRevision &&
        loadingRevision === null
      ) {
        void loadRevision(latestStatus.revision);
      }
    } catch (error) {
      connectionError = error.message || String(error);
    } finally {
      polling = false;
      updateStatus();
    }
  }

  const resizeObserver = new ResizeObserver(() => {
    const width = Math.max(1, viewport.clientWidth);
    const height = Math.max(1, viewport.clientHeight);
    renderer.setSize(width, height);
    camera.aspect = width / height;
    camera.updateProjectionMatrix();
  });
  resizeObserver.observe(viewport);
  renderer.setAnimationLoop(() => {
    controls.update();
    renderer.render(scene, camera);
  });
  void pollStatus();
  setInterval(pollStatus, 1000);
}

try {
  startViewer();
} catch (error) {
  statusText.textContent = "Viewer could not start";
  errorText.textContent = error.message || String(error);
  emptyText.textContent =
    "A working WebGL browser is required to display the model.";
}
