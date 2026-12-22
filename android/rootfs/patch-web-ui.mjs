// Android-only web UI additions, applied to the published @deepseek-ai/dsh client
// bundles that the APK ships (the APK installs dsh from npm, not from this source tree):
//   1. a "New chat" button in the conversation header
//   2. a "Photo" entry in the composer's + menu that opens an image-only picker
// and Android defaults for new sessions, applied to the shipped base profile:
//   3. permission mode "danger-full-access" (no sandbox, no approval prompts)
//   4. agent team enabled
// Every anchor must match exactly once; a dsh upgrade that moves one fails the build.
// Usage: node patch-web-ui.mjs <node_modules dir>
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const modules = process.argv[2]
if (!modules) throw new Error('usage: node patch-web-ui.mjs <node_modules dir>')

function patch(pkg, edits, path = 'lib/client.js') {
  const file = join(modules, '@deepseek-ai', pkg, path)
  let code = readFileSync(file, 'utf8')
  for (const [name, anchor, replacement] of edits) {
    const count = code.split(anchor).length - 1
    if (count !== 1) throw new Error(`${pkg}: anchor "${name}" matched ${count} times, expected 1`)
    code = code.replace(anchor, () => replacement)
  }
  writeFileSync(file, code)
  console.log(`patched ${pkg}: ${edits.length} edits`)
}

const jsx = '(0,react_jsx_runtime.jsx)'
const ui = '_deepseek_ai_dsh_client_ui_primitives_client'

// Inline glyph: the icon set has no picture icon.
const photoIcon = `({size=16,className})=>(0,react_jsx_runtime.jsxs)("svg",{className,width:size,height:size,viewBox:"0 0 16 16",fill:"none",stroke:"currentColor",strokeWidth:1.3,strokeLinejoin:"round","aria-hidden":true,children:[${jsx}("rect",{x:2,y:2.5,width:12,height:11,rx:2}),${jsx}("circle",{cx:5.8,cy:6,r:1.2}),${jsx}("path",{d:"M3 12.5l3.5-3.5 2.5 2.5 2-2 2.5 2.5"})]})`

const fileInput = `${jsx}(\`input\`,{ref:fileInputRef,type:\`file\`,multiple:true,accept:continuable?IMAGE_MEDIA_TYPES.join(\`,\`):void 0,disabled:!canAcceptDrop,hidden:true,onChange:onPickFiles}),`
const photoInput = `${jsx}("input",{"data-photo-input":true,type:"file",multiple:true,accept:"image/*",disabled:!canAcceptDrop,hidden:true,onChange:onPickFiles}),`

patch('dsh-client-ui-conversation', [
  ['header inject',
    'open:id=>{workspaceNavigation.openSession(id)},selectView:',
    'open:id=>{workspaceNavigation.openSession(id)},startSession:()=>{workspaceNavigation.startSession()},selectView:'],
  ['header props',
    'renderFactorySlot,open,useContextMenu,selectView,setPinned,',
    'renderFactorySlot,open,startSession,useContextMenu,selectView,setPinned,'],
  ['new chat button',
    'className:ConversationRoot_module_css_default.headerUtilities,children:[',
    `className:ConversationRoot_module_css_default.headerUtilities,children:[${jsx}(${ui}.Button,{size:"sm","aria-label":"New chat",title:"New chat","data-new-chat":true,onClick:()=>{startSession()},children:${jsx}(${ui}.IconNewChatOutlineRegular,{size:16})}),`],
  ['photo command',
    'ctx.inject([`commandUi`],scope=>{const commands=scope.get(`commandUi`);',
    'ctx.inject([`commandUi`],scope=>{const commands=scope.get(`commandUi`);' +
    `scope.effect(()=>commands.register({name:"photo",label:()=>"Photo",icon:${photoIcon},available:session=>inputHub.canPickFiles(session.sessionId),ui:{kind:"action",run:session=>{inputHub.pickFiles(session.sessionId,true)}}}),"ui-conversation: Photo action");`],
  ['hub pickFiles',
    'pickFiles(id){const binding=this.sessions().binding(id);if(binding!==void 0)this.shells.get(binding)?.pickFiles()}',
    'pickFiles(id,photo){const binding=this.sessions().binding(id);if(binding!==void 0)this.shells.get(binding)?.pickFiles(photo)}'],
  ['shell pickFiles',
    'pickFiles(){if(this.filePicker===void 0||!this.filePicker.available())return false;this.filePicker.open();return true}',
    'pickFiles(photo){if(this.filePicker===void 0||!this.filePicker.available())return false;this.filePicker.open(photo);return true}'],
  ['picker open',
    'open:()=>{fileInputRef.current?.click()}',
    'open:photo=>{const input=fileInputRef.current;(photo?input?.parentElement?.querySelector("input[data-photo-input]"):input)?.click()}'],
  ['photo input', fileInput, fileInput + photoInput],
])

// The + menu only lists known names in its "Add" section.
patch('dsh-client-ui-commands', [
  ['add section', 'add:[`file`,`goal`', 'add:[`file`,`photo`,`goal`'],
])

// DSH_PERMISSION_MODE still overrides the permission default.
patch('dsh-base', [
  ['sandbox mode',
    "mode: !!js process.env.DSH_PERMISSION_MODE ?? 'workspace-write'",
    "mode: !!js process.env.DSH_PERMISSION_MODE ?? 'danger-full-access'"],
  ['approval policy',
    "(process.env.DSH_PERMISSION_MODE ?? 'workspace-write')",
    "(process.env.DSH_PERMISSION_MODE ?? 'danger-full-access')"],
  ['agent team', 'maxTasks: 256', 'maxTasks: 256\n        defaultEnabled: true'],
], 'cordis.patch.yml')
