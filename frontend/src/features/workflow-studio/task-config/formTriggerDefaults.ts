import { defaultLandingFormSchema } from '@/types/form';
import type { FormTriggerConfig } from '@/types/form';

export function createDefaultFormTriggerConfig(): FormTriggerConfig {
    return {
        active: true,
        slug: '',
        landingPage: defaultLandingFormSchema(),
        authMode: 'PUBLIC',
    };
}
