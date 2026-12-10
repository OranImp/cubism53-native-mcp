"""Canvas metadata through real stdio, native undo, CMO3 and SDK."""
import os
from pathlib import Path
import subprocess

from PIL import Image


async def check_canvas(invoke, work, editor):
    uid = (await invoke('create_blank_project', width=256, height=256))['document_uid']

    async def call(op, **kwargs):
        return await invoke(op, document_uid=uid, **kwargs)

    initial = await call('edit_canvas_info')
    assert not initial['applied']
    before = (await call('document'))['revision']
    for value in (0, -1, 1e100, 1e-100):
        await call('edit_canvas_info', pixels_per_unit=value, reject='PPU' if value in (0, -1, 1e-100) else 'finite')
        assert (await call('document'))['revision'] == before
    await call('edit_canvas_info', width=0, reject='dimensions')
    await call('edit_canvas_info', origin_x=2**32, reject='less than or equal')
    Image.new('RGBA', (32, 32), (70, 120, 160, 255)).save(work/'canvas-input.png')
    mesh = await call('import_png', path='canvas-input.png', name='Canvas mesh', affine=[1,0,0,1,32,32])
    original = await call('object', object_guid=mesh['guid'])
    await call('render_png', path='canvas-before.png', width=256, height=256, base_pose='default')
    updated = await call('edit_canvas_info', origin_x=101, origin_y=123, pixels_per_unit=200)
    expected = dict(width=256, height=256, origin_x=101, origin_y=123, pixels_per_unit=200)
    assert updated['canvas_info'] == expected
    await call('edit_canvas_info', pixels_per_unit=300, expected_revision=before, reject='revision changed')
    await call('render_png', path='canvas-after.png', width=256, height=256, base_pose='default')
    assert (work/'canvas-before.png').read_bytes() == (work/'canvas-after.png').read_bytes()
    assert await call('object', object_guid=mesh['guid']) == original
    await call('undo')
    assert (await call('edit_canvas_info'))['canvas_info'] == initial['canvas_info']
    await call('redo')
    assert (await call('edit_canvas_info'))['canvas_info'] == expected
    await call('edit_canvas_info', width=320, height=384)
    assert (await call('document'))['canvas_width'] == 320
    assert await call('object', object_guid=mesh['guid']) == original
    await call('undo')
    assert (await call('edit_canvas_info'))['canvas_info'] == expected
    assert (await call('save_as_new', path='canvas-info.cmo3'))['saved']
    await call('close_saved', wait_seconds=5)
    uid = (await invoke('open_project', path='canvas-info.cmo3', wait_seconds=10))['document_uid']
    assert (await call('edit_canvas_info'))['canvas_info'] == expected
    atlas = await call('edit_texture_atlas', action='create_page', name='Canvas atlas', width=256, height=256)
    await call('edit_texture_atlas', action='auto_layout', page_guid=atlas['pages'][0]['guid'])
    classes = work/'canvas-sdk'
    classes.mkdir()
    lib = str(editor/'app/lib/*')
    subprocess.run(['javac', '--release', '17', '-cp',lib, '-d',str(classes),
                    str(Path(__file__).with_name('CanvasSdkCheck.java'))], check=True, timeout=30)
    for version in ('5.0', '5.3'):
        export = await call('export_runtime_model', directory='canvas-'+version, name='canvas', target_version=version)
        subprocess.run([str(editor/'app/jre/bin/java.exe'),
                        '-Djava.library.path=app/dll64;app/dll64/windows-amd64',
                        '-cp',str(classes)+os.pathsep+lib,'cubism53.mcp.CanvasSdkCheck',
                        str(Path(export['model3']).with_suffix('').with_suffix('.moc3'))],
                       cwd=editor,check=True,timeout=25)
    await call('save_as_new', path='canvas-atlas.cmo3')
    await call('close_saved', wait_seconds=5)
    print('CANVAS_INFO_UNDO_REOPEN_SDK_PPU_OK',flush=True)
