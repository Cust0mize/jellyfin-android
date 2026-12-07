(() => {
    try {
        if (window.EvKinoBridge) {
            const creds = window.EvKinoBridge.consumePendingCredentials();
            if (creds) {
                window.localStorage.setItem('jellyfin_credentials', creds);
            }
        }
    } catch (e) {}
    const scripts = [
        '/native/nativeshell.js',
        '/native/EventEmitter.js',
        document.currentScript.src.concat('?deferred=true&ts=', Date.now())
    ];
    for (const script of scripts) {
        const scriptElement = document.createElement('script');
        scriptElement.src = script;
        scriptElement.charset = 'utf-8';
        scriptElement.setAttribute('defer', '');
        document.body.appendChild(scriptElement);
    }
    document.currentScript.remove();
})();
