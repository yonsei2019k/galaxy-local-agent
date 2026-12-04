import '../fonts.css'
import '../tokens.css'
import './ui.css'
import './preview.css'
import { createRoot } from 'react-dom/client'
import { ComponentPreview } from './ComponentPreview'

const root = document.getElementById('root')
if (root) createRoot(root).render(<ComponentPreview sheetOpen={new URLSearchParams(location.search).has('sheet')} />)
