"""Visible write ranges, bounded reference context and optional FK seam blending."""
import numpy as np


def range_plan(region, total, context=30, transition=0):
    a, b = region
    if any(type(v) is not int for v in (a,b,total,context,transition)) or not 0 <= a < b < total or not 0 <= context <= 120 or not 0 <= transition <= 60:
        raise ValueError("上下文或过渡范围无效")
    n = min(transition, (b-a)//2)
    return {"write_range":[a,b], "context_range":[max(0,a-context),min(total-1,b+context)],
        "transition_ranges":[[a,a+n],[b-n,b]] if n else [], "transition_frames":n}


def condition_mask(preserved, frozen, plan):
    """Exterior stays exact even when only nearby poses condition diffusion."""
    from editor_project import range_mask
    result = np.zeros_like(preserved)
    a,b = plan["context_range"]
    result[a:b+1] = preserved[a:b+1]
    result |= range_mask(frozen, len(result))
    return result


def blend_transition(output, reference, plan, skeleton, protected):
    """Blend local rotations/root then FK; never interpolate joint positions."""
    if not plan["transition_frames"]: return output
    import torch
    from scipy.spatial.transform import Rotation
    from kimodo.constraints import compute_global_heading
    result = {k:np.asarray(v).copy() for k,v in output.items()}
    a,b = plan["write_range"]; n=plan["transition_frames"]
    ids=np.asarray([i for i in range(a,b+1) if not protected[i] and min(i-a,b-i)<n],dtype=int)
    if not len(ids): return result
    u=np.minimum(ids-a,b-ids)/n
    weight=(u*u*u*(10+u*(-15+6*u))).astype(np.float32)
    old=reference["local_rot_mats"][ids]
    for candidate in range(len(result["posed_joints"])):
        new=result["local_rot_mats"][candidate,ids]
        delta=Rotation.from_matrix((np.swapaxes(old,-1,-2)@new).reshape(-1,3,3)).as_rotvec().reshape(len(ids),77,3)
        local=old@Rotation.from_rotvec((delta*weight[:,None,None]).reshape(-1,3)).as_matrix().reshape(-1,77,3,3)
        roots=reference["root_positions"][ids]*(1-weight[:,None])+result["root_positions"][candidate,ids]*weight[:,None]
        with torch.inference_mode():
            rotations,positions,_=skeleton.fk(torch.as_tensor(local,dtype=torch.float32,device=skeleton.device),
                torch.as_tensor(roots,dtype=torch.float32,device=skeleton.device))
            if "global_root_heading" in result:
                result["global_root_heading"][candidate,ids]=compute_global_heading(positions[None],skeleton)[0].cpu().numpy()
        result["local_rot_mats"][candidate,ids]=local
        result["root_positions"][candidate,ids]=roots
        result["global_rot_mats"][candidate,ids]=rotations.cpu().numpy()
        result["posed_joints"][candidate,ids]=positions.cpu().numpy()
        if "smooth_root_pos" in result:
            old_smooth=reference.get("smooth_root_pos",reference["root_positions"])[ids]
            result["smooth_root_pos"][candidate,ids]=old_smooth*(1-weight[:,None])+result["smooth_root_pos"][candidate,ids]*weight[:,None]
        if "foot_contacts" in result and "foot_contacts" in reference:
            # Labels are discrete, including -1 for unknown. No invented contact lock.
            near=ids[weight<.5]
            result["foot_contacts"][candidate,near]=reference["foot_contacts"][near]
    return result
