# KayKit Adventurers 1.0 (CC0) - provenance & inventory

## Source (no login/paywall)
- GitHub (official KayKit-Game-Assets org): https://github.com/KayKit-Game-Assets/KayKit-Character-Pack-Adventures-1.0
- Upstream itch.io page: https://kaylousberg.itch.io/kaykit-adventurers
- Download used: `git clone --depth 1 https://github.com/KayKit-Game-Assets/KayKit-Character-Pack-Adventures-1.0.git` to /tmp/opencode/humans-cc0-dl/, plus curl spot-check of Knight.glb from raw.githubusercontent.com (sha256 identical to clone: 60428e3abc09ba83e595d256e3af8c5c976b46cdae599f0802fc82b4a3445168).
- Why this pack over Quaternius: quaternius.com pack pages (Universal Animation Library 1/2 = animations-only, 1 model, needs a separate base-character pack; Ultimate Animated Character page) expose no direct .zip href (grep found only patreon.com/quaternius / Discord claim links), whereas KayKit ships mesh+rig+76 animations in single self-contained GLBs from a direct GitHub clone. Kenney/OpenGameArt had no rigged+animated human pack with bare-fist+ranged clips found in this pass.

## License evidence (CC0)
- LICENSE.txt (copied alongside this file): 'License: (Creative Commons Zero, CC0) http://creativecommons.org/publicdomain/zero/1.0/ ... free to use in personal, educational and commercial projects.' Creator Kay Lousberg, 13/03/2023.
- README.upstream.md Features: 'Free for personal and commercial use, no attribution required. (CC0 Licensed)'; footer: 'Licensed under CC0 1.0 Universal'.
- Suggested assets/LEDGER.json entry: id=kaykit-adventurers, asset='assets/humans-cc0/kaykit-adventurers-1.0/', source='https://github.com/KayKit-Game-Assets/KayKit-Character-Pack-Adventures-1.0 (itch: kaylousberg.itch.io/kaykit-adventurers)', license='CC0 1.0', status='approved', credit='Kay Lousberg / KayKit (not required by CC0)'.

## Files (GLB, self-contained: 1 embedded BIN buffer/no uri, PNG texture embedded as image bufferView; external *_texture.png copies also included)
| file | bytes | animations | skin joints | sha256 |
|---|---|---|---|---|
| characters/Barbarian.glb | 3613268 | 76 | 41 | cefc311a0e10c7858b6141f5ada7e33268727564fb8ac1347aab97d000669cc6 |
| characters/Knight.glb | 3659532 | 76 | 41 | 60428e3abc09ba83e595d256e3af8c5c976b46cdae599f0802fc82b4a3445168 |
| characters/Mage.glb | 3589240 | 76 | 41 | cf898585da33fab50c724d31605fb931eb2912e6d2280092141e98ca81ad507d |
| characters/Rogue.glb | 3616284 | 76 | 41 | e825437cd4d2ee9c1960b517a74a69101e33eb409ae7fa8cedc7134a998fbb7d |
| characters/Rogue_Hooded.glb | 3597652 | 76 | 41 | 93e6e25213009952276d9cf34f5d96a243767334c66f280db0433ddfabb91545 |
- FBX duplicates exist upstream (Characters/fbx/*.fbx) but were NOT copied: GLB is native here, no FBX2glTF conversion needed.
- Recommended primary for Eclipse bots: characters/Knight.glb (armored read). Alts: Barbarian/Rogue/Rogue_Hooded/Mage - identical animation list and 41-joint skin in all five (verified programmatically).

## Skin joints (41, identical in all GLBs) - pass these names to Skeleton
root, hips, spine, chest, upperarm.l, lowerarm.l, wrist.l, hand.l, handslot.l, upperarm.r, lowerarm.r, wrist.r, hand.r, handslot.r, head, upperleg.l, lowerleg.l, foot.l, toes.l, upperleg.r, lowerleg.r, foot.r, toes.r, kneeIK.l, control-toe-roll.l, control-heel-roll.l, control-foot-roll.l, heelIK.l, IK-foot.l, IK-toe.l, kneeIK.r, control-toe-roll.r, control-heel-roll.r, control-foot-roll.r, heelIK.r, IK-foot.r, IK-toe.r, elbowIK.l, handIK.l, elbowIK.r, handIK.r

## Required-clip mapping (Eclipse needs -> KayKit clip names)
| needed | clip(s) |
|---|---|
| idle | Idle (also Unarmed_Idle for bare-fist stance) |
| walk | Walking_A / Walking_B / Walking_C, Walking_Backwards |
| run | Running_A / Running_B, Running_Strafe_Left / Running_Strafe_Right |
| crouch | NONE in pack (no Crouch_* clip) - procedural fallback pose required (worker8) |
| jump | Jump_Start, Jump_Idle, Jump_Land, Jump_Full_Short, Jump_Full_Long |
| melee bare-fist (default weapon) | Unarmed_Melee_Attack_Punch_A, Unarmed_Melee_Attack_Punch_B, Unarmed_Melee_Attack_Kick, Unarmed_Idle, Unarmed_Pose |
| gun-fire | 1H_Ranged_Shoot, 1H_Ranged_Shooting, 2H_Ranged_Shoot, 2H_Ranged_Shooting; aim: 1H_Ranged_Aiming, 2H_Ranged_Aiming (poses authored for crossbow/bow, arms/head usable for gun) |
| reload | 1H_Ranged_Reload, 2H_Ranged_Reload |
| death | Death_A, Death_B (+ Death_A_Pose / Death_B_Pose end poses) |

## All 76 animation names (identical in every GLB)
- 1H_Melee_Attack_Chop
- 1H_Melee_Attack_Slice_Diagonal
- 1H_Melee_Attack_Slice_Horizontal
- 1H_Melee_Attack_Stab
- 1H_Ranged_Aiming
- 1H_Ranged_Reload
- 1H_Ranged_Shoot
- 1H_Ranged_Shooting
- 2H_Melee_Attack_Chop
- 2H_Melee_Attack_Slice
- 2H_Melee_Attack_Spin
- 2H_Melee_Attack_Spinning
- 2H_Melee_Attack_Stab
- 2H_Melee_Idle
- 2H_Ranged_Aiming
- 2H_Ranged_Reload
- 2H_Ranged_Shoot
- 2H_Ranged_Shooting
- Block
- Block_Attack
- Block_Hit
- Blocking
- Cheer
- Death_A
- Death_A_Pose
- Death_B
- Death_B_Pose
- Dodge_Backward
- Dodge_Forward
- Dodge_Left
- Dodge_Right
- Dualwield_Melee_Attack_Chop
- Dualwield_Melee_Attack_Slice
- Dualwield_Melee_Attack_Stab
- Hit_A
- Hit_B
- Idle
- Interact
- Jump_Full_Long
- Jump_Full_Short
- Jump_Idle
- Jump_Land
- Jump_Start
- Lie_Down
- Lie_Idle
- Lie_Pose
- Lie_StandUp
- PickUp
- Running_A
- Running_B
- Running_Strafe_Left
- Running_Strafe_Right
- Sit_Chair_Down
- Sit_Chair_Idle
- Sit_Chair_Pose
- Sit_Chair_StandUp
- Sit_Floor_Down
- Sit_Floor_Idle
- Sit_Floor_Pose
- Sit_Floor_StandUp
- Spellcast_Long
- Spellcast_Raise
- Spellcast_Shoot
- Spellcasting
- T-Pose
- Throw
- Unarmed_Idle
- Unarmed_Melee_Attack_Kick
- Unarmed_Melee_Attack_Punch_A
- Unarmed_Melee_Attack_Punch_B
- Unarmed_Pose
- Use_Item
- Walking_A
- Walking_B
- Walking_Backwards
- Walking_C

## Mesh-node caveat for renderer/wiring workers (Knight example)
- Skinned body mesh nodes: 50:Knight_ArmLeft, 51:Knight_ArmRight, 52:Knight_Body, 53:Knight_Head, 54:Knight_LegLeft, 55:Knight_LegRight.
- Non-skinned gear/weapon mesh nodes (children of hand/head bones; hide for bare-fist default, keep selectively): 0:1H_Sword_Offhand, 1:Badge_Shield, 2:Rectangle_Shield, 3:Round_Shield, 4:Spike_Shield, 10:1H_Sword, 11:2H_Sword, 17:Knight_Helmet, 19:Knight_Cape.
- Equivalent gear nodes exist per character (e.g. Barbarian_* / Mage_* / Rogue cape+knife nodes).

## Gitignore note (action for lead/worker9 - NOT done by downloader)
- Project `.gitignore:17` is `*.glb`; its only GLB exception today is `!assets/operators/**/*.glb` (.gitignore:20). Verified: `git check-ignore -v assets/humans-cc0/kaykit-adventurers-1.0/characters/Knight.glb` -> `.gitignore:17:*.glb`.
- To commit this pack, add `!assets/humans-cc0/**/*.glb` to .gitignore (and check scripts/validate-assets.js, which per .gitignore:19 validates the operators exception). Files are present on disk regardless of ignore status.
- Crouch gap: pack has no Crouch_* clip; worker8 procedural fallback must cover crouch.
