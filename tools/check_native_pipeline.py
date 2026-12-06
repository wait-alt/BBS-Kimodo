"""Real offline native multiprompt/postprocessing smoke, including constraints."""
import json
from pathlib import Path
import sys
import time

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "bridge"))
from model_assets import configure_cache, inspect_assets, write_json
from gpu_lock import gpu_lease


def main():
    directory = ROOT / "runtime/native-pipeline-0.3.1"
    directory.mkdir(parents=True, exist_ok=True)
    models = ROOT / "runtime/models"
    assets = inspect_assets(models)
    assert assets["weights_ready"]
    configure_cache(models)
    sys.path.insert(0, str(ROOT / "kimodo-main"))
    import numpy as np
    import torch
    from nf4_encoder import preencode
    from kimodo import load_model
    from kimodo.constraints import FullBodyConstraintSet, EndEffectorConstraintSet, Root2DConstraintSet
    from kimodo.tools import seed_everything
    from kimodo.exports.motion_io import save_kimodo_npz
    from editor_exports import ExportStore
    prompts = ["A person walks forward.", "A person stops and turns left.", "A person waves their right hand."]
    started = time.monotonic()
    records = []
    with gpu_lease(models):
        encoder = preencode(prompts, models / assets["text_encoder"]["directory"])
        model = load_model(modelname="kimodo-soma-rp-v1", device="cuda:0", text_encoder=encoder)
        constraints = []
        with torch.inference_mode():
            for label, texts, lengths, samples, post in [
                ("single-postprocess", prompts[:1], [60], 1, True),
                ("three-segments-two-candidates", prompts, [45,45,30], 2, True),
                ("three-segments-no-postprocess", prompts, [45,45,30], 1, False),
                ("three-segments-constrained", prompts, [45,45,30], 1, True)]:
                seed_everything(42)
                result = model(texts, lengths, num_denoising_steps=50, num_samples=samples,
                    multi_prompt=True, num_transition_frames=5, post_processing=post, constraint_lst=constraints if "constrained" in label else [])
                shape = tuple(result["posed_joints"].shape)
                assert shape == (samples,sum(lengths),77,3), (label,shape)
                for value in result.values():
                    assert torch.isfinite(value).all(), label
                for candidate in range(samples):
                    single = {key:value[candidate].cpu().numpy() for key,value in result.items()}
                    save_kimodo_npz(str(directory / (label + f"-{candidate}.npz")),single)
                    if post and len(texts)>1:
                        export = ExportStore(directory / "exports").publish(single,fps=model.fps,metadata={"prompts":texts,"segment_frames":lengths,"postprocess":post,"candidate":candidate})
                        assert len(json.loads(Path(export["motion_path"]).read_text())["frames"]) == sum(lengths)
                records.append({"case":label,"frames":sum(lengths),"candidates":samples,"postprocess":post,"shape":shape,"passed":True})
                print("NATIVE_PIPELINE_CASE_OK " + label,flush=True)
                if label == "single-postprocess":
                    # Convert the real 77-joint result back to the model subset for native constraints.
                    idx = model.skeleton.get_skel_slice(model.skeleton.somaskel77)
                    posed = result["posed_joints"][0,:,idx]
                    rots = result["global_rot_mats"][0,:,idx]
                    smooth = result["smooth_root_pos"][0][:,[0,2]]
                    # Match native UI: temporal/joint indices on CPU, values on CUDA.
                    frame = torch.tensor([0])
                    constraints = [FullBodyConstraintSet(model.skeleton,frame,posed[:1],rots[:1],smooth[:1]),
                        EndEffectorConstraintSet(model.skeleton,frame,posed[:1],rots[:1],smooth[:1],joint_names=["RightHand"]),
                        Root2DConstraintSet(model.skeleton,torch.tensor([119]),smooth[:1])]
    write_json(directory / "report.json", {"real_ai_generation":True,"offline":True,"cases":records,
        "elapsed_seconds":time.monotonic()-started,"in_game_visual_verified":False})


if __name__ == "__main__":
    main()
