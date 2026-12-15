// caih-slot __SLOT__
'use strict';
// The data tree and the process-manager entry point never move during an upgrade.
const path = require('node:path');
const slot = path.join(__dirname,'.caih-releases','__SLOT__');
process.env.MUSIC_ROOT ||= __dirname;
if (require.main === module && process.argv[2] === '--prepare-audio') {
    require(path.join(slot,'server','prepare.js'));
} else if (require.main === module && process.argv[2] === '--check-sources') {
    require(path.join(slot,'server','settings.js')).configure(process.env.MUSIC_ROOT);
    process.argv.splice(2,1);
    require(path.join(slot,'tools','check-sources.js'));
} else {
    const server = require(path.join(slot,'server.js'));
    if (require.main === module) server.listen(Number(process.env.PORT || 31415), process.env.HOST || '0.0.0.0',
        () => console.log('caih listening on port ' + server.address().port));
    module.exports = server;
}
