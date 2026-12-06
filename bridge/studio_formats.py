"""CPU-only upstream format worker, avoiding model imports in the HTTP process."""
import argparse
import os
from pathlib import Path
import sys

os.environ["CUDA_VISIBLE_DEVICES"] = ""
ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "kimodo-main"))


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode",choices=["bvh-import","bvh-export"])
    parser.add_argument("--input",type=Path,required=True)
    parser.add_argument("--output",type=Path,required=True)
    parser.add_argument("--standard-tpose",action="store_true")
    args=parser.parse_args()
    import numpy as np
    import torch
    from kimodo.skeleton import SOMASkeleton77
    from kimodo.exports.bvh import bvh_to_kimodo_motion, motion_to_bvh
    from studio_motion import load_motion
    if args.mode=="bvh-import":
        motion,fps=bvh_to_kimodo_motion(args.input,standard_tpose=args.standard_tpose)
        np.savez_compressed(args.output,**{k:v.detach().cpu().numpy() for k,v in motion.items()},mocap_frame_rate=fps)
        load_motion(args.output)
    else:
        motion,fps=load_motion(args.input)
        text=motion_to_bvh(torch.as_tensor(motion["local_rot_mats"],dtype=torch.float32),torch.as_tensor(motion["root_positions"],dtype=torch.float32),skeleton=SOMASkeleton77(),fps=fps,standard_tpose=args.standard_tpose)
        args.output.write_text(text,encoding="utf-8")


if __name__=="__main__": main()
