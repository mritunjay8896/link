const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const HOST_UID = "host_alice_123";
const VIEWER_UID = "viewer_bob_456";
const INTRUDER_UID = "intruder_eve_789";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function createValidRoomPayload(now) {
  return {
    hostUid: HOST_UID,
    hostName: "Alice Phone",
    status: "waiting",
    allowTouch: false,
    createdAt: new Date(now - 2000),
    updatedAt: new Date(now - 2000),
    expiresAt: new Date(now + 120000),
  };
}

test("Unauthenticated users cannot read or write signaling rooms", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const now = Date.now();
  await assertFails(unauthDb.collection("rooms").doc("482915").get());
  await assertFails(unauthDb.collection("rooms").get());
  await assertFails(
    unauthDb.collection("rooms").doc("482915").set(createValidRoomPayload(now))
  );
});

test("Invalid room codes and ghost fields are rejected", async () => {
  const hostDb = testEnv.authenticatedContext(HOST_UID).firestore();
  const now = Date.now();

  await assertFails(
    hostDb.collection("rooms").doc("abc123").set(createValidRoomPayload(now))
  );
  await assertFails(
    hostDb.collection("rooms").doc("12345").set(createValidRoomPayload(now))
  );
  await assertFails(
    hostDb.collection("rooms").doc("482915").set({
      ...createValidRoomPayload(now),
      allowTouch: true, // Host cannot pre-approve touch on create
    })
  );
  await assertFails(
    hostDb.collection("rooms").doc("482915").set({
      ...createValidRoomPayload(now),
      isAdmin: true, // Ghost field
    })
  );
});

test("Full pairing handshake, approval, Trickle ICE, isolation, and immediate delete", async () => {
  const hostDb = testEnv.authenticatedContext(HOST_UID).firestore();
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const intruderDb = testEnv.authenticatedContext(INTRUDER_UID).firestore();
  const now = Date.now();
  const roomRefHost = hostDb.collection("rooms").doc("482915");
  const roomRefViewer = viewerDb.collection("rooms").doc("482915");
  const roomRefIntruder = intruderDb.collection("rooms").doc("482915");

  // 1. Host creates waiting room
  await assertSucceeds(roomRefHost.set(createValidRoomPayload(now)));

  // 2. Unfiltered list query must fail (blocks room scraping)
  await assertFails(intruderDb.collection("rooms").get());

  // 3. Viewer reads exact waiting room and requests join
  await assertSucceeds(roomRefViewer.get());
  await assertSucceeds(
    roomRefViewer.update({
      viewerUid: VIEWER_UID,
      viewerName: "Bob Pixel",
      viewerWantsTouch: true,
      status: "requested",
      updatedAt: new Date(now - 1000),
    })
  );

  // 4. Intruder CANNOT read, approve, or inject SDP/ICE into requested room
  await assertFails(roomRefIntruder.get());
  await assertFails(
    roomRefIntruder.update({
      status: "approved",
      allowTouch: true,
      updatedAt: new Date(now - 500),
    })
  );

  // 5. Viewer CANNOT self-approve
  await assertFails(
    roomRefViewer.update({
      status: "approved",
      allowTouch: true,
      updatedAt: new Date(now - 500),
    })
  );

  // 6. Host approves with allowTouch=true
  await assertSucceeds(
    roomRefHost.update({
      status: "approved",
      allowTouch: true,
      updatedAt: new Date(now - 500),
    })
  );

  // 7. SDP Offer / Answer exchange
  await assertSucceeds(
    roomRefHost.update({
      offerSdp: "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n",
      offerType: "offer",
      updatedAt: new Date(now - 400),
    })
  );
  await assertSucceeds(
    roomRefViewer.update({
      answerSdp: "v=0\r\no=- 2 2 IN IP4 127.0.0.1\r\n",
      answerType: "answer",
      updatedAt: new Date(now - 300),
    })
  );

  // 8. Trickle ICE candidates strictly isolated to hostUid & approved viewerUid
  await assertSucceeds(
    roomRefHost.collection("offerCandidates").doc("cand1").set({
      hostUid: HOST_UID,
      viewerUid: VIEWER_UID,
      sdpMid: "0",
      sdpMLineIndex: 0,
      candidate: "candidate:1 1 udp 2122260223 192.168.1.2 50000 typ host",
      createdAt: new Date(now - 200),
    })
  );
  await assertSucceeds(
    roomRefViewer
      .collection("offerCandidates")
      .where("viewerUid", "==", VIEWER_UID)
      .get()
  );
  await assertFails(
    roomRefIntruder
      .collection("offerCandidates")
      .where("viewerUid", "==", VIEWER_UID)
      .get()
  );
  await assertFails(
    roomRefIntruder.collection("answerCandidates").doc("bad1").set({
      hostUid: HOST_UID,
      viewerUid: INTRUDER_UID,
      sdpMid: "0",
      sdpMLineIndex: 0,
      candidate: "candidate:bad",
      createdAt: new Date(now - 200),
    })
  );

  // 9. Immediate room delete upon P2P connection
  await assertSucceeds(roomRefHost.delete());
});

test("Scenario 2: Decline terminal lock, mid-session allowTouch toggle, and TTL bound", async () => {
  const hostDb = testEnv.authenticatedContext(HOST_UID).firestore();
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const now = Date.now();

  // Expired TTL beyond 5-minute rule ceiling must fail
  await assertFails(
    hostDb.collection("rooms").doc("111222").set({
      ...createValidRoomPayload(now),
      expiresAt: new Date(now + 10 * 60 * 1000),
    })
  );

  // Valid room -> Viewer requests -> Host declines -> Terminal lock enforced
  const declinedRoomHost = hostDb.collection("rooms").doc("333444");
  const declinedRoomViewer = viewerDb.collection("rooms").doc("333444");
  await assertSucceeds(declinedRoomHost.set(createValidRoomPayload(now)));
  await assertSucceeds(
    declinedRoomViewer.update({
      viewerUid: VIEWER_UID,
      viewerName: "Bob",
      viewerWantsTouch: true,
      status: "requested",
      updatedAt: new Date(now - 1000),
    })
  );
  await assertSucceeds(
    declinedRoomHost.update({
      status: "declined",
      allowTouch: false,
      updatedAt: new Date(now - 800),
    })
  );
  // Terminal lock: neither host nor viewer may re-open or publish offer after decline
  await assertFails(
    declinedRoomHost.update({
      status: "approved",
      allowTouch: true,
      updatedAt: new Date(now - 500),
    })
  );
  await assertFails(
    declinedRoomViewer.update({
      answerSdp: "v=0",
      answerType: "answer",
      updatedAt: new Date(now - 500),
    })
  );

  // Approved room -> Host toggles allowTouch mid-session; Viewer cannot self-elevate
  const activeHost = hostDb.collection("rooms").doc("555666");
  const activeViewer = viewerDb.collection("rooms").doc("555666");
  await assertSucceeds(activeHost.set(createValidRoomPayload(now)));
  await assertSucceeds(
    activeViewer.update({
      viewerUid: VIEWER_UID,
      viewerName: "Bob",
      viewerWantsTouch: false,
      status: "requested",
      updatedAt: new Date(now - 1000),
    })
  );
  await assertSucceeds(
    activeHost.update({
      status: "approved",
      allowTouch: false,
      updatedAt: new Date(now - 800),
    })
  );
  await assertFails(
    activeViewer.update({
      allowTouch: true,
      updatedAt: new Date(now - 500),
    })
  );
  await assertSucceeds(
    activeHost.update({
      allowTouch: true,
      updatedAt: new Date(now - 400),
    })
  );
  await assertSucceeds(
    activeHost.update({
      allowTouch: false,
      updatedAt: new Date(now - 300),
    })
  );
});

test("Scenario 3: Hijack attempt, immutable field tampering, and oversized SDP/ICE poisoning", async () => {
  const hostDb = testEnv.authenticatedContext(HOST_UID).firestore();
  const viewerDb = testEnv.authenticatedContext(VIEWER_UID).firestore();
  const intruderDb = testEnv.authenticatedContext(INTRUDER_UID).firestore();
  const now = Date.now();

  const roomHost = hostDb.collection("rooms").doc("777888");
  const roomViewer = viewerDb.collection("rooms").doc("777888");
  const roomIntruder = intruderDb.collection("rooms").doc("777888");

  await assertSucceeds(roomHost.set(createValidRoomPayload(now)));
  await assertSucceeds(
    roomViewer.update({
      viewerUid: VIEWER_UID,
      viewerName: "Bob",
      viewerWantsTouch: true,
      status: "requested",
      updatedAt: new Date(now - 1000),
    })
  );

  // Intruder cannot hijack an already-requested room
  await assertFails(
    roomIntruder.update({
      viewerUid: INTRUDER_UID,
      viewerName: "Eve",
      viewerWantsTouch: true,
      status: "requested",
      updatedAt: new Date(now - 900),
    })
  );

  // Host approves Bob
  await assertSucceeds(
    roomHost.update({
      status: "approved",
      allowTouch: true,
      updatedAt: new Date(now - 800),
    })
  );

  // Immutable field tampering must fail (hostUid / createdAt / expiresAt)
  await assertFails(
    roomHost.update({
      hostUid: INTRUDER_UID,
      updatedAt: new Date(now - 500),
    })
  );
  await assertFails(
    roomHost.update({
      createdAt: new Date(now - 500),
      updatedAt: new Date(now - 500),
    })
  );

  // Oversized SDP offer (>32768 chars) must fail
  await assertFails(
    roomHost.update({
      offerSdp: "v=0" + "A".repeat(33000),
      offerType: "offer",
      updatedAt: new Date(now - 500),
    })
  );

  // Oversized ICE candidate (>2048 chars) must fail
  await assertFails(
    roomHost.collection("offerCandidates").doc("huge").set({
      hostUid: HOST_UID,
      viewerUid: VIEWER_UID,
      sdpMid: "0",
      sdpMLineIndex: 0,
      candidate: "candidate:" + "X".repeat(2100),
      createdAt: new Date(now - 200),
    })
  );

  // Intruder cannot delete a participant's room
  await assertFails(roomIntruder.delete());
});

