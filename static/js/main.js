/* Shared browser helpers for ReelRelay. */

(function () {
    'use strict';

    const YOUTUBE_HOSTS = new Set([
        'youtube.com',
        'www.youtube.com',
        'm.youtube.com',
        'music.youtube.com',
        'youtube-nocookie.com',
        'www.youtube-nocookie.com',
        'youtu.be',
        'www.youtu.be'
    ]);

    const INSTAGRAM_HOSTS = new Set([
        'instagram.com',
        'www.instagram.com',
        'm.instagram.com',
        'instagr.am',
        'www.instagr.am'
    ]);

    const FACEBOOK_HOSTS = new Set([
        'facebook.com',
        'www.facebook.com',
        'm.facebook.com',
        'web.facebook.com',
        'mbasic.facebook.com',
        'fb.watch',
        'www.fb.watch'
    ]);

    const SHORT_PREFIXES = ['/embed/', '/v/', '/shorts/', '/live/'];
    const YOUTUBE_POST_PATH = /^\/post\/[A-Za-z0-9_-]{10,}\/?$/;
    const INSTAGRAM_PREFIXES = ['/p/', '/reel/', '/reels/', '/tv/', '/stories/'];
    const FACEBOOK_HINTS = ['/watch', '/video.php', '/videos/', '/reel/', '/reels/', '/share/', '/stories/'];

    function parseUrl(value) {
        const raw = String(value || '').trim();
        if (!raw) return null;
        try {
            return new URL(/^https?:\/\//i.test(raw) ? raw : 'https://' + raw);
        } catch (error) {
            return null;
        }
    }

    function rawQueryHasList(raw) {
        const query = raw.includes('?') ? raw.slice(raw.indexOf('?') + 1).split('#')[0] : '';
        return query.split('&').some((pair) => {
            if (!pair) return false;
            const index = pair.indexOf('=');
            if (index === -1) return false;
            const key = pair.slice(0, index);
            const value = pair.slice(index + 1);
            return key.toLowerCase() === 'list' && value.trim() !== '';
        });
    }

    function isPlaylistUrl(value) {
        const raw = String(value || '').trim();
        if (!/^https?:\/\//i.test(raw)) return false;
        const parsed = parseUrl(raw);
        if (!parsed) return false;
        if (!/^https?:$/.test(parsed.protocol)) return false;
        if (parsed.pathname.toLowerCase().includes('/playlist')) return true;
        return rawQueryHasList(raw);
    }

    function isYouTubeUrl(value) {
        const raw = String(value || '').trim();
        if (!raw) return false;
        if (/^[A-Za-z0-9_-]{11}$/.test(raw)) return true;

        const parsed = parseUrl(raw);
        if (!parsed) return false;
        if (!/^https?:$/.test(parsed.protocol)) return false;
        if (!YOUTUBE_HOSTS.has(parsed.hostname.toLowerCase())) return false;
        if (isPlaylistUrl(raw)) return true;

        if (parsed.hostname.toLowerCase().endsWith('youtu.be')) {
            return /^[A-Za-z0-9_-]{11}$/.test(parsed.pathname.split('/').filter(Boolean)[0] || '');
        }

        if (parsed.pathname === '/watch' || parsed.pathname === '/watch/') {
            const id = parsed.searchParams.get('v') || '';
            return /^[A-Za-z0-9_-]{11}$/.test(id);
        }

        if (SHORT_PREFIXES.some((prefix) => parsed.pathname.startsWith(prefix))) {
            const parts = parsed.pathname.split('/').filter(Boolean);
            return /^[A-Za-z0-9_-]{11}$/.test(parts[1] || '');
        }

        // Community posts use a much longer, case-sensitive id and are handled
        // by the backend instead of yt-dlp.
        if (YOUTUBE_POST_PATH.test(parsed.pathname)) return true;

        return false;
    }

    function isInstagramUrl(value) {
        const parsed = parseUrl(value);
        if (!parsed) return false;
        if (!/^https?:$/.test(parsed.protocol)) return false;
        if (!INSTAGRAM_HOSTS.has(parsed.hostname.toLowerCase())) return false;
        const path = parsed.pathname.toLowerCase();
        if (!INSTAGRAM_PREFIXES.some((prefix) => path.startsWith(prefix))) return false;
        return path.split('/').filter(Boolean).length >= 2;
    }

    function isFacebookUrl(value) {
        const parsed = parseUrl(value);
        if (!parsed) return false;
        if (!/^https?:$/.test(parsed.protocol)) return false;
        const host = parsed.hostname.toLowerCase();
        if (!FACEBOOK_HOSTS.has(host)) return false;
        const path = parsed.pathname.toLowerCase();
        if (host.endsWith('fb.watch')) {
            return path.split('/').filter(Boolean).length >= 1;
        }
        if (FACEBOOK_HINTS.some((hint) => path.includes(hint))) return true;
        return Boolean(parsed.searchParams.get('v'));
    }

    function detectPlatform(value) {
        if (isYouTubeUrl(value)) return 'youtube';
        if (isInstagramUrl(value)) return 'instagram';
        if (isFacebookUrl(value)) return 'facebook';
        if (isPlaylistUrl(value)) {
            const parsed = parseUrl(value);
            const host = parsed ? parsed.hostname.toLowerCase() : '';
            if (YOUTUBE_HOSTS.has(host)) return 'youtube';
            if (INSTAGRAM_HOSTS.has(host)) return 'instagram';
            if (FACEBOOK_HOSTS.has(host)) return 'facebook';
        }
        return null;
    }

    function isSupportedUrl(value) {
        return detectPlatform(value) !== null;
    }

    const PLATFORM_META = {
        youtube: { label: 'YouTube', icon: 'bi-youtube', article: 'a' },
        instagram: { label: 'Instagram', icon: 'bi-instagram', article: 'an' },
        facebook: { label: 'Facebook', icon: 'bi-facebook', article: 'a' }
    };

    // A link can point at a full video, a short/reel, a post or a story. The
    // home page uses this to say what it recognised instead of a generic
    // "looks good" note.
    function detectMediaType(value) {
        const platform = detectPlatform(value);
        if (!platform) return null;

        const parsed = parseUrl(value);
        const path = parsed ? parsed.pathname.toLowerCase() : '';

        if (isPlaylistUrl(value)) return 'playlist';

        if (platform === 'youtube') {
            if (path.startsWith('/shorts/')) return 'short';
            if (parsed && YOUTUBE_POST_PATH.test(parsed.pathname)) return 'post';
            if (path.startsWith('/live/')) return 'live video';
            return 'video';
        }

        if (platform === 'instagram') {
            if (path.startsWith('/reel')) return 'reel';
            if (path.startsWith('/stories/')) return 'story';
            if (path.startsWith('/p/')) return 'post';
            return 'video';
        }

        if (path.includes('/reel')) return 'reel';
        if (path.includes('/stories/')) return 'story';
        if (path.includes('/share/')) return 'post';
        return 'video';
    }

    function describeUrl(value) {
        const platform = detectPlatform(value);
        if (!platform) return null;

        const meta = PLATFORM_META[platform];
        const type = detectMediaType(value);
        return {
            platform,
            platformLabel: meta.label,
            icon: meta.icon,
            type,
            message: 'I found ' + meta.article + ' ' + meta.label + ' ' + type + '.'
        };
    }

    const ICONS = {
        info: 'bi-info-circle',
        success: 'bi-check-circle',
        warning: 'bi-exclamation-triangle',
        danger: 'bi-x-octagon'
    };

    function stack() {
        let container = document.getElementById('toastStack');
        if (!container) {
            container = document.createElement('div');
            container.id = 'toastStack';
            container.className = 'toast-stack';
            container.setAttribute('aria-live', 'polite');
            document.body.appendChild(container);
        }
        return container;
    }

    function toast(message, type = 'info', timeout = 6000) {
        const container = stack();
        const item = document.createElement('div');
        item.className = 'toast-item toast-' + (ICONS[type] ? type : 'info');
        item.setAttribute('role', type === 'danger' ? 'alert' : 'status');

        const icon = document.createElement('i');
        icon.className = 'bi ' + (ICONS[type] || ICONS.info);

        const text = document.createElement('span');
        text.className = 'toast-message';
        text.textContent = message;

        const close = document.createElement('button');
        close.type = 'button';
        close.className = 'toast-close';
        close.setAttribute('aria-label', 'Dismiss notification');
        close.innerHTML = '&times;';

        let removed = false;
        const remove = () => {
            if (removed) return;
            removed = true;
            item.classList.add('is-leaving');
            setTimeout(() => item.remove(), 220);
        };

        close.addEventListener('click', remove);
        item.append(icon, text, close);
        container.appendChild(item);

        if (timeout > 0) {
            setTimeout(remove, timeout);
        }
        return item;
    }

    async function copyText(text) {
        try {
            if (navigator.clipboard && window.isSecureContext) {
                await navigator.clipboard.writeText(text);
                return true;
            }
        } catch (error) {
            /* Fall through to the legacy selection copy below. */
        }
        let area = null;
        try {
            area = document.createElement('textarea');
            area.value = String(text || '');
            area.setAttribute('readonly', '');
            area.style.position = 'fixed';
            area.style.top = '-1000px';
            area.style.opacity = '0';
            document.body.appendChild(area);
            area.focus();
            area.select();
            return document.execCommand('copy');
        } catch (error) {
            return false;
        } finally {
            if (area && area.parentNode) area.parentNode.removeChild(area);
        }
    }

    document.addEventListener('DOMContentLoaded', () => {
        if (window.bootstrap && window.bootstrap.Tooltip) {
            document.querySelectorAll('[data-bs-toggle="tooltip"]').forEach((element) => {
                new window.bootstrap.Tooltip(element);
            });
        }

        document.querySelectorAll('a[href^="#"]').forEach((anchor) => {
            anchor.addEventListener('click', (event) => {
                const id = anchor.getAttribute('href');
                if (!id || id === '#') return;
                const target = document.querySelector(id);
                if (!target) return;
                event.preventDefault();
                target.scrollIntoView({ behavior: 'smooth', block: 'start' });
            });
        });

        // Never leave the loading overlay up when navigating back/forward.
        window.addEventListener('pageshow', () => {
            const loader = document.getElementById('pageLoader');
            if (loader) loader.hidden = true;
        });
    });

    window.ReelRelay = {
        isSupportedUrl,
        isPlaylistUrl,
        detectPlatform,
        detectMediaType,
        describeUrl,
        isYouTubeUrl,
        toast,
        copyText
    };
})();
