mobilefacenet.tflite — REQUIRED for offline face matching, NOT in git
=====================================================================

Drop the model here:

    app/src/main/assets/mobilefacenet.tflite                       (~5 MB)

and the matching server-side export in the backend repo (d:\vownextjs\vowerp3be):

    tools/models/mobilefacenet.onnx                                (the SAME weights)

Both files are binaries and are deliberately not committed. Without them the app
still builds and runs — FaceEngine.isAvailable() returns false and face matching
simply stays online-only, exactly as it behaved before offline support existed.
Everything else — offline attendance by employee code, the outbox, the Sync
Center — works regardless.

Requirements
------------
  input   112 x 112 x 3 RGB, pixels scaled to [-1, 1] as (px - 127.5) / 128
  output  192-d float embedding (the code reads the real output size at load
          time, so a 128-d model also works — but it must be the same model on
          both sides, because vectors from two models are not comparable)

The full alignment contract both sides must follow (v2: landmark crop — eyes +
mouth define the square, NOT the detector's box) is documented at the top of
tools/offline_sync/mobileface.py (backend repo) and again in FaceEngine.kt. Do
not change one without the other; a change bumps MOBILE_MODEL_VER on both
sides and needs a full re-backfill.

Before you ship it
------------------
Run the Part G evaluation on real enrolment photos first — this is the one
unproven assumption the whole offline plan rests on. From the backend repo:

    python tools/offline_sync/eval_mobile_face_model.py export --tenant sls --out gallery/ --limit 200
    # photograph ~30 of those people on the shop floor, 3-5 shots each,
    # into probes/<emp_code>/
    python tools/offline_sync/eval_mobile_face_model.py score --gallery gallery/ --probes probes/

If rank-1 accuracy is under ~95%, use a heavier model (an ArcFace/ResNet TFLite
build, ~25 MB) instead of tuning thresholds to hide the problem.

After you have the numbers, set the thresholds server-side — no rebuild needed:

    USE sls;
    UPDATE sync_client_config SET config_value='0.62' WHERE config_key='face_accept_threshold';
    UPDATE sync_client_config SET config_value='0.55' WHERE config_key='face_review_threshold';
    UPDATE sync_client_config SET config_value='0.05' WHERE config_key='face_margin_threshold';

Then backfill the enrolment photos (no worker has to re-enrol):

    python tools/offline_sync/backfill_mobile_embeddings.py --tenant sls
