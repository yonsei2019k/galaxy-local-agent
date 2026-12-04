import '../fonts.css'
import '../tokens.css'
import './ui.css'
import './preview.css'
import '../character/character.css'
import { createRoot } from 'react-dom/client'
import { ComponentPreview } from './ComponentPreview'
import { ScreenMirror, mirrorScreens, type MirrorScreen } from './ScreenMirrors'

const params = new URLSearchParams(location.search)
const screen = params.get('screen') as MirrorScreen | null
const root = document.getElementById('root')
if (root) createRoot(root).render(screen && mirrorScreens.includes(screen)
  ? <ScreenMirror screen={screen} />
  : <ComponentPreview sheetOpen={params.has('sheet')} />)
