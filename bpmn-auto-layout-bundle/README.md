# BPMN Auto Layout Bundle

Bundle for [bpmn-auto-layout](https://github.com/bpmn-io/bpmn-auto-layout) library with all dependencies for use with GraalVM.

## Purpose

GraalVM cannot resolve ES module dependencies (like `bpmn-moddle`, `min-dash`) when loading JavaScript modules. 
This bundle packages all dependencies into a single file that GraalVM can execute.

## How to Update Library Version

### 1. Install new version

```bash
npm install --save-exact bpmn-auto-layout@<version>
```

Example:
```bash
npm install --save-exact bpmn-auto-layout@1.1.1
```

> **Note:** Pin an exact version (without `^`). Versions `1.2.0`–`1.3.0` have an upstream bug in `setExpandedPropertyToModdleElements` / `expandGridHorizontally` that crashes when non-SubProcess `bpmndi:BPMNShape` elements carry `isExpanded="true"`, which ECOS BPMN export writes on standard shapes. Verify new versions against real ECOS process definitions before upgrading.

### 2. Build bundle

```bash
npx rollup -c
```

### 3. Deploy to Spring Boot

```bash
cp dist/bpmn-auto-layout-bundle.umd.js ../src/main/resources/js/bpmn-auto-layout/bundle.umd.js
```

### 4. Test

```bash
cd ..
./mvnw test -Dtest=BpmnAutoLayoutServiceTest
```

## Check Available Versions

```bash
npm view bpmn-auto-layout versions --json
```
