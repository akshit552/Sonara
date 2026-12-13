import { useRef } from 'react'
import { prefersReducedMotion } from '../hooks.js'

/**
 * A frame around real screenshots of the app.
 *
 * Every screen stays mounted and cross-fades on `data-on`, so the frame never
 * resizes between beats and the device doesn't jump while it's pinned.
 *
 * Fitted with realistic camera punch-hole and specular glass glare.
 */
export default function Phone({ shots, index }) {
  const phoneRef = useRef(null)

  const handleMouseEnter = (e) => {
    e.currentTarget._cachedRect = e.currentTarget.getBoundingClientRect()
  }

  const handleMouseMove = (e) => {
    if (prefersReducedMotion()) return
    let rect = e.currentTarget._cachedRect
    if (!rect) {
      rect = e.currentTarget.getBoundingClientRect()
      e.currentTarget._cachedRect = rect
    }
    const x = (e.clientX - rect.left) / rect.width
    const y = (e.clientY - rect.top) / rect.height
    const rx = ((0.5 - y) * 10).toFixed(2)
    const ry = ((x - 0.5) * 10).toFixed(2)
    e.currentTarget.style.setProperty('--rx', `${rx}deg`)
    e.currentTarget.style.setProperty('--ry', `${ry}deg`)
    e.currentTarget.style.setProperty('--gx', `${(x * 100).toFixed(1)}%`)
    e.currentTarget.style.setProperty('--gy', `${(y * 100).toFixed(1)}%`)
  }

  const handleMouseLeave = (e) => {
    e.currentTarget.style.setProperty('--rx', '0deg')
    e.currentTarget.style.setProperty('--ry', '0deg')
  }

  return (
    <div
      ref={phoneRef}
      className="phone"
      onMouseEnter={handleMouseEnter}
      onMouseMove={handleMouseMove}
      onMouseLeave={handleMouseLeave}
    >
      <div className="phone-screen">
        <div className="phone-camera" aria-hidden="true" />
        <div className="phone-glare" aria-hidden="true" />
        {shots.map((shot, i) => (
          <img
            key={shot.src}
            className="phone-shot"
            data-on={i === index}
            src={shot.src}
            alt={i === index ? shot.alt : ''}
            aria-hidden={i !== index}
            width="592"
            height="1322"
            loading={i === 0 ? 'eager' : 'lazy'}
            decoding="async"
          />
        ))}
      </div>
    </div>
  )
}
