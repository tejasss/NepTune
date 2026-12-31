// Every request comes here (see vercel.json): one function however many features there are.
import health from '../features/health.mjs';
import links from '../features/links.mjs';
import { router } from '../lib/router.mjs';

const handle = router([...health, ...links]);

export { handle as GET, handle as POST, handle as PUT, handle as PATCH, handle as DELETE };
