"""Generate bounded performance samples inside portable_smoke's isolated project."""
import asyncio
import hashlib
import json
import math
import statistics
import time

from PIL import Image
from psd_tools import PSDImage
from psd_tools.api.layers import PixelLayer


async def measure(name, operation, repeats=10):
    await operation()
    elapsed = []
    result = None
    for _ in range(repeats):
        start = time.perf_counter()
        result = await operation()
        elapsed.append((time.perf_counter() - start) * 1000)
    print(f'PERF {name} p50_ms={statistics.median(elapsed):.3f} '
          f'p95_ms={sorted(elapsed)[math.ceil(.95 * len(elapsed)) - 1]:.3f} '
          f'response_bytes={len(json.dumps(result, separators=(",", ":")).encode())}', flush=True)
    return result


async def physics_trace(invoke, work, pid, extended):
    import psutil

    doc = (await invoke('open_project', path='audited.cmo3', wait_seconds=12))['document_uid']

    async def model(op, **arguments):
        return await invoke(op, document_uid=doc, **arguments)

    rows = (await model('objects', sections=['parameters']))['parameters']
    parameters = [row['id'] for row in rows if row['id'] != 'ParamAngleZ'][:16]
    group = (await model('physics'))['groups'][0]['guid']
    await model('edit_physics_groups', edits=[{'action': 'update', 'group_guid': group,
        'outputs': [{'parameter_id': name, 'type': 'angle', 'weight': 50, 'vertex_index': 1}
                    for name in parameters]}])
    frames = [{'ParamAngleZ': (i % 10) - 5} for i in range(36000)]
    process = psutil.Process(pid)
    start_working_set = process.memory_info().rss
    peak = start_working_set
    start = time.perf_counter()
    launched = await model('simulate_physics', frames=frames, warmup_frames=0,
                           execution='job', request_id='perf-36000')

    async def tail():
        return await invoke('job_status', job_id=launched['job_id'], frame_offset=35996, frame_limit=4)

    for _ in range(500):
        peak = max(peak, process.memory_info().rss)
        page = await tail()
        if page['state'] in ('succeeded', 'failed'):
            break
        await asyncio.sleep(.01)
    assert page['state'] == 'succeeded', page
    print(f'PERF trace_36000 seconds={time.perf_counter() - start:.3f} '
          f'base_rss_mib={start_working_set / 2**20:.0f} peak_rss_mib={peak / 2**20:.0f}', flush=True)
    assert page['result']['frame_count'] == len(frames)
    assert page['result']['next_frame_offset'] is None
    assert [row['frame'] for row in page['result']['frames']] == list(range(35996, 36000))
    first = await invoke('job_status', job_id=launched['job_id'], frame_offset=0, frame_limit=4)
    empty = await invoke('job_status', job_id=launched['job_id'], frame_offset=len(frames), frame_limit=4)
    assert not empty['result']['frames']
    expected = await model('simulate_physics', frames=frames[:4], warmup_frames=0)
    assert first['result']['frames'] == expected['frames']
    assert (await measure('trace_last_page', tail, 30)) == page
    # Compare the default v0.4.2 replay to the optional compact status.
    replay_args = dict(frames=frames, warmup_frames=0, execution='job', request_id='perf-36000')
    if extended:
        small = await measure('trace_replay', lambda: model('simulate_physics', **replay_args, compact=True), 4)
        assert small['job_id'] == launched['job_id']
        assert 'frames' not in small['result'] and small['result']['frame_count'] == 36000
        assert small == await invoke('job_status', job_id=small['job_id'], compact=True)
    else:
        full = await measure('trace_replay', lambda: model('simulate_physics', **replay_args), 4)
        assert len(full['result']['frames']) == 36000

    trace_file = await model('simulate_physics', frames=frames, warmup_frames=0, trace_path='full-trace.json')
    rows = json.loads((work/'full-trace.json').read_text(encoding='utf8'))['frames']
    assert trace_file['frame_count'] == len(rows) == len(frames)
    assert rows[-4:] == page['result']['frames']
    trace_digest = hashlib.sha256(json.dumps(rows, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    print(f'PERF trace_36000_sha256={trace_digest}', flush=True)
    if extended:
        broken = [*frames[:-1], {'MissingParameter': 1}]
        await model('simulate_physics', frames=broken, warmup_frames=0,
                    trace_path='failed-trace.json', reject='Parameter not found')
        assert not (work/'failed-trace.json').exists()
    receipt = await model('simulate_physics', frames=frames[:256], warmup_frames=0, trace_path='perf-trace.json')
    written = json.loads((work / 'perf-trace.json').read_text(encoding='utf8'))
    assert receipt['frame_count'] == len(written['frames']) == 256
    assert written == await model('simulate_physics', frames=frames[:256], warmup_frames=0)
    content = (work / 'perf-trace.json').read_bytes()
    await model('simulate_physics', frames=frames[:4], warmup_frames=0,
                trace_path='perf-trace.json', reject='FileAlreadyExistsException')
    assert (work / 'perf-trace.json').read_bytes() == content
    await model('undo')


async def offset_track(invoke, work, extended):
    opened = await invoke('open_project', path='offset-audit.can3', wait_seconds=12)
    doc = opened['document_uid']

    async def anim(op, **arguments):
        return await invoke(op, document_uid=doc, **arguments)

    track = (await anim('edit_animation_tracks', action='append', model_path='expanded.cmo3',
                        start_frame=0, duration_frames=10, internal_offset=10000))['track']['guid']
    options = dict(track_guid=track, parameter_id='ParamAngleX')
    await anim('set_timeline_keys', **options, frame_space='scene', keys=[{'frame': 3, 'value': 9}])
    sampled = await anim('sample_timeline_parameters', **options, frames=[10003])
    assert sampled['samples'] == [{'frame': 10003, 'value': 9}]
    assert (await anim('get_timeline_keys', **options, start_frame=10003, end_frame=10003))['keys'][0]['frame'] == 10003
    removed = await anim('remove_timeline_keys', **options, frames=[10003], **({'compact': True} if extended else {}))
    if extended:
        assert removed['removed_frames'] == [10003] and 'keys' not in removed
    assert not (await anim('get_timeline_keys', **options))['keys']
    await anim('undo')
    assert (await anim('sample_timeline_parameters', **options, frame_space='scene', frames=[3]))['samples'][0]['value'] == 9
    await anim('export_motion3', track_guid=track, path='perf-offset.motion3.json')
    assert json.loads((work/'perf-offset.motion3.json').read_text(encoding='utf8'))['Meta']['CurveCount'] >= 1
    assert (await anim('save_as_new', path='perf-offset.can3'))['saved']
    await anim('close_saved', wait_seconds=6)
    doc = (await invoke('open_project', path='perf-offset.can3', wait_seconds=12))['document_uid']
    assert (await anim('get_timeline_keys', **options))['keys'][0]['frame'] == 10003
    await anim('close_saved', wait_seconds=6)
    print('PERF_OFFSET_FRAME_ROUNDTRIP_OK', flush=True)

    doc = (await invoke('open_project', path='perf-offset.can3', wait_seconds=12))['document_uid']
    await anim('edit_animation_scene', patch={'duration_frames': 2200})
    track = (await anim('edit_animation_tracks', action='append', model_path='expanded.cmo3',
                        start_frame=0, duration_frames=2000))['track']['guid']
    options = dict(track_guid=track, parameter_id='ParamAngleX')
    keys = [{'frame': frame, 'value': 1 if frame % 2 == 0 else 0} for frame in range(1600)]
    await anim('set_timeline_keys', **options, keys=keys)
    read = await measure('timeline_one_key', lambda: anim('get_timeline_keys', **options, start_frame=1598, end_frame=1598))
    assert read['keys'] == [{'frame': 1598, 'value': 1, 'interpolation': 'linear'}]

    async def single_edit():
        receipt = await anim('batch_edit_timeline', edits=[{**options, 'keys': [{'frame': 1598, 'value': 2}]}],
                             **({'compact': True} if extended else {}))
        await anim('undo')
        return receipt

    receipt = await measure('timeline_edit_one_undo', single_edit)
    assert len(receipt['curves'][0]['keys']) == (1 if extended else 1600)


async def layered_assets(invoke, work, count):
    for variant, color in [('base', '#8844aa'), ('incoming', '#449988')]:
        psd = PSDImage.new('RGBA', (256, 256), color=(0, 0, 0, 0))
        layer = Image.new('RGBA', (4, 4), color)
        for i in range(count):
            PixelLayer.frompil(layer, psd, f'Layer {i:04}', left=(i % 40) * 6, top=(i // 40) * 6)
        psd.save(work / f'perf-{count}-{variant}.psd')
    start = time.perf_counter()
    imported = await invoke('import_psd', path=f'perf-{count}-base.psd')
    print(f'PERF psd_{count}_import seconds={time.perf_counter() - start:.3f}', flush=True)
    assert len(imported['layers']) == count
    assert all(len(layer['material_guids']) == len(layer['art_mesh_guids']) == 1 for layer in imported['layers'])
    assert len({layer['art_mesh_guids'][0] for layer in imported['layers']}) == count
    doc = imported['document_uid']

    async def model(op, **arguments):
        return await invoke(op, document_uid=doc, **arguments)

    async def pd_plan():
        return await model('plan_psd_reimport', path=f'perf-{count}-incoming.psd')

    plan = await measure(f'psd_{count}', pd_plan, 5)
    assert not plan['conflicts'] and not plan['missing'] and len(plan['updates']) == count, {
        key: len(plan[key]) for key in ('conflicts', 'missing', 'updates', 'additions')}
    if count != 1000:
        return
    async def alternating():
        await pd_plan()
        return await model('plan_psd_reimport', path=f'perf-{count}-base.psd')

    assert len((await measure('psd_1000_alternating_pair', alternating, 8))['updates']) == count
    objects = (await model('objects', sections=['objects']))['objects']
    page = await measure('objects_1000_page', lambda: model('objects', sections=['objects'], offset=555, limit=20))
    assert page['objects'] == objects[555:575]
    guids = [row['guid'] for row in reversed(objects)]
    evaluated = await measure('evaluate_1000_reverse', lambda: model('evaluate', object_guids=guids), 5)
    assert [row['guid'] for row in evaluated['objects']] == guids
    edits = [{'operation': 'rename_object', 'arguments': {'object_guid': obj['guid'], 'name': f'Batch {i}'}}
             for i, obj in enumerate(objects[:128])]

    async def batch():
        plan = await model('edit_batch', mode='plan', edits=edits)
        result = await model('edit_batch', mode='apply', edits=edits, plan_id=plan['plan_id'])
        await model('undo')
        return result

    assert len((await measure('batch_128_plan_apply_undo', batch, 6))['impact']) == len(edits)
    assert (await model('objects', sections=['objects']))['objects'] == objects
    await model('redo')
    renamed = (await model('objects', sections=['objects'], limit=len(edits)))['objects']
    assert [row['name'] for row in renamed] == [edit['arguments']['name'] for edit in edits]
    await model('undo')
    assert (await model('objects', sections=['objects']))['objects'] == objects
    atlas = await model('edit_texture_atlas', action='create_page', name='Perf atlas', width=512, height=512)
    page_guid = atlas['pages'][0]['guid']
    placements = [{'material_guid': material['guid'], 'page_guid': page_guid, 'x': i % 40 * 10, 'y': i // 40 * 10}
                  for i, material in enumerate(atlas['unplaced_materials'])]
    assert len(placements) == count
    check = await measure('atlas_1000_sparse', lambda: model('edit_texture_atlas', action='place',
                                                            placements=placements, preflight=True), 8)
    assert check['ready'], check
    collision = [{**row, 'x': 0, 'y': 0} for row in placements[:80]]
    check = await measure('atlas_80_dense', lambda: model('edit_texture_atlas', action='place',
                                                         placements=collision, preflight=True), 5)
    assert len(check['conflicts']) == 80 * 79 // 2, check.keys()
    assert check['conflicts'][0]['other_material_guid'] == placements[0]['material_guid']


async def dense_rename(invoke, work):
    Image.new('RGBA', (64, 64), '#7a4599').save(work/'dense.png')
    uid = (await invoke('create_blank_project', width=256, height=256))['document_uid']

    async def model(op, **arguments):
        return await invoke(op, document_uid=uid, **arguments)

    mesh = (await model('import_png', path='dense.png', name='Dense mesh',
                        affine=[1, 0, 0, 1, 0, 0]))['guid']
    side = 23
    positions = [coordinate for y in range(side) for x in range(side) for coordinate in (x * 2, y * 2)]
    indices = []
    for y in range(side - 1):
        for x in range(side - 1):
            a = y * side + x
            indices.extend([a, a+1, a+side, a+1, a+side+1, a+side])
    await model('set_mesh_topology', object_guid=mesh, positions=positions, indices=indices)
    await model('add_parameter_keys', object_guid=mesh, parameter_id='ParamAngleX', values=[-10, 10])
    guids = [mesh]
    for _ in range(7):
        copies = await model('duplicate_objects', object_guids=guids)
        guids.extend(copies['guid_map'].values())
    edits = [{'operation': 'rename_object', 'arguments': {'object_guid': guid, 'name': f'Dense {i}'}}
             for i, guid in enumerate(guids)]

    async def rename():
        plan = await model('edit_batch', mode='plan', edits=edits)
        result = await model('edit_batch', mode='apply', edits=edits, plan_id=plan['plan_id'])
        await model('undo')
        return result

    receipt = await measure('batch_128_dense_plan_apply_undo', rename, 6)
    assert len(receipt['impact']) == 128


async def runtime_attachments(invoke, work):
    doc = (await invoke('import_psd', path='revision-1.psd'))['document_uid']

    async def model(op, **arguments):
        return await invoke(op, document_uid=doc, **arguments)

    atlas = await model('edit_texture_atlas', action='create_page', name='Runtime atlas', width=512, height=512)
    await model('edit_texture_atlas', action='auto_layout', page_guid=atlas['pages'][0]['guid'])
    motions = [{'group': f'Group{i}', 'path': 'expanded.motion3.json'} for i in range(64)]
    expressions = [{'name': f'Expression{i}', 'path': 'blend.exp3.json'} for i in range(64)]
    options = dict(motions=motions, expressions=expressions, physics_path='expanded.physics3.json')
    ready = await measure('preflight_128_shared_attachments', lambda: model('preflight_runtime_export', **options))
    assert ready['ready'] and len(ready['attachments']) == 3, ready
    count = 10000
    motion = {'Version': 3, 'Meta': {'Duration': count / 60, 'Fps': 60, 'CurveCount': 1,
                                     'TotalSegmentCount': count, 'TotalPointCount': count + 1},
              'Curves': [{'Target': 'Parameter', 'Id': 'ParamAngleX', 'Segments': [0, 0]}]}
    for frame in range(1, count + 1):
        motion['Curves'][0]['Segments'].extend([0, frame / 60, frame % 2])
    (work/'large.motion3.json').write_text(json.dumps(motion), encoding='utf8')
    repeated = [{'group': f'Group{i}', 'path': 'large.motion3.json'} for i in range(128)]
    large = await measure('preflight_128_large_motion_references',
                          lambda: model('preflight_runtime_export', motions=repeated), 6)
    assert large['ready'] and len(large['attachments']) == 1

    source_motion = (work/'expanded.motion3.json').read_bytes()
    distinct = []
    for i in range(128):
        name = f'independent-{i}.motion3.json'
        (work/name).write_bytes(source_motion)
        distinct.append({'group': 'Independent', 'path': name})
    check = await measure('preflight_128_distinct_attachments',
                          lambda: model('preflight_runtime_export', motions=distinct), 6)
    assert check['ready'] and len(check['attachments']) == 128
    await model('render_png', path='perf-runtime-before.png', width=256, height=256)
    for i in range(3):
        job = await model('export_runtime_package', directory=f'perf-export-{i}', name='perf', request_id=f'perf-export-{i}', **options)
        for _ in range(150):
            result = await invoke('job_status', job_id=job['job_id'])
            if result['state'] in ('succeeded', 'failed'):
                break
            await asyncio.sleep(.025)
        assert result['state'] == 'succeeded', result
        package = json.loads((work/f'perf-export-{i}'/'perf.model3.json').read_text(encoding='utf8'))
        assert len(package['FileReferences']['Motions']) == len(motions)
        assert len(package['FileReferences']['Expressions']) == len(expressions)
    await model('render_png', path='perf-runtime-after.png', width=256, height=256)
    with Image.open(work/'perf-runtime-before.png') as before, Image.open(work/'perf-runtime-after.png') as after:
        assert before.tobytes() == after.tobytes()


async def check_performance(invoke, work, pid, extended, scope):
    if scope != 'assets':
        await offset_track(invoke, work, extended)
        await physics_trace(invoke, work, pid, extended)
        await runtime_attachments(invoke, work)
    if scope != 'runtime':
        for layers in (1000, 100):
            await layered_assets(invoke, work, layers)
        await dense_rename(invoke, work)
